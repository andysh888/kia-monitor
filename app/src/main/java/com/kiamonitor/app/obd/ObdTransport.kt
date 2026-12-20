/*
 * Транспорт обмена с адаптером: интерфейс ObdTransport и реализация
 * через Bluetooth SPP — подключение, запись команды, чтение ответа
 * до '>' с таймаутом, фоновый поток чтения и корректное отключение.
 */
package com.kiamonitor.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Результат физической команды с явным признаком получения prompt '>'. */
sealed interface TransportResult {
    /** Команда завершилась prompt; text — накопленный ответ без '>'. */
    data class Prompt(val text: String) : TransportResult

    /** Таймаут ожидания prompt; partial — накопленные байты до таймаута. */
    data class Timeout(val partial: String) : TransportResult

    /** Соединение закрыто до получения prompt. */
    data class Eof(val partial: String) : TransportResult

    /** Ошибка ввода-вывода/транспорта до получения prompt. */
    data class Error(val cause: Throwable, val partial: String) : TransportResult
}

interface ObdTransport {
    val isConnected: Boolean
    val readFailure: Throwable? get() = null
    val handedOff: Boolean get() = false

    fun hasPendingInput(): Boolean = false
    fun pendingPreview(): String = ""
    fun consumePendingPrompt(): String? = null

    /** Устанавливает соединение с устройством и возвращает результат операции. */
    suspend fun connect(device: BluetoothDevice): Result<Unit>

    /** Отправляет команду и ждёт полный ответ до prompt либо типизированную ошибку. */
    suspend fun requestResult(command: String, timeoutMs: Long): TransportResult = try {
        TransportResult.Prompt(request(command, timeoutMs))
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        TransportResult.Error(error, "")
    }

    /**
     * Совместимая обёртка над requestResult: возвращает текст только при prompt,
     * иначе выбрасывает IOException/исходную ошибку.
     */
    suspend fun request(command: String, timeoutMs: Long): String {
        return when (val result = requestResult(command, timeoutMs)) {
            is TransportResult.Prompt -> result.text
            is TransportResult.Timeout -> throw IOException("Таймаут ответа ELM327")
            is TransportResult.Eof -> throw IOException("Соединение ELM327 закрыто")
            is TransportResult.Error -> throw result.cause
        }
    }

    /** Закрывает соединение и освобождает ресурсы. */
    suspend fun disconnect()
}

internal fun LinkedBlockingQueue<Int>.consumeElmPrompt(): String? {
    val bytes = take(1024)
    val end = bytes.indexOf('>'.code)
    if (end < 0 || bytes.any { it < 0 }) return null
    repeat(end + 1) { poll() }
    return bytes.take(end + 1).joinToString("") { it.toChar().toString() }
}

class BluetoothSppTransport(
    private val adapter: BluetoothAdapter,
) : ObdTransport {

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val EOF = -1
    }

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    override var handedOff = false
        private set

    @Volatile
    override var readFailure: Throwable? = null
        private set

    internal fun interruptForHandoff() {
        handedOff = true
        isConnected = false
        incoming.offer(EOF)
        runCatching { socket?.close() }
    }

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    private var channelSynced: Boolean = false

    private val incoming = LinkedBlockingQueue<Int>()
    private var readerThread: Thread? = null

    override fun pendingPreview(): String = incoming.take(96).joinToString("") {
        if (it == EOF) "<EOF>" else it.toChar().toString()
    }

    override fun consumePendingPrompt(): String? = incoming.consumeElmPrompt()

    override fun hasPendingInput(): Boolean {
        while (true) {
            val pending = incoming.peek() ?: return false
            if (pending == EOF || !pending.toChar().isWhitespace()) return true
            incoming.poll()
        }
    }

    /** Подключается по SPP, перебирая несколько способов открытия RFCOMM-канала. */
    @SuppressLint("MissingPermission")
    override suspend fun connect(device: BluetoothDevice): Result<Unit> = withContext(Dispatchers.IO) {
        disconnect()
        readFailure = null

        runCatching { adapter.cancelDiscovery() }

        val attempts: List<() -> BluetoothSocket> = listOf(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            { createChannelOneSocket(device) },
        )

        var lastError: Exception? = null
        for (attempt in attempts) {
            if (handedOff) break
            var candidate: BluetoothSocket? = null
            try {
                candidate = attempt()
                socket = candidate
                if (handedOff) throw IOException("ELM327 освобождён для программы-исключения")
                connectWithTimeout(candidate, 15000L)
                if (handedOff) throw IOException("ELM327 освобождён для программы-исключения")
                isConnected = true
                incoming.clear()
                channelSynced = true
                startReader(candidate)
                return@withContext Result.success(Unit)
            } catch (cancelled: CancellationException) {
                runCatching { candidate?.close() }
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                runCatching { candidate?.close() }
                socket = null
            }
        }

        isConnected = false
        Result.failure(lastError ?: IOException("Не удалось открыть RFCOMM-канал"))
    }

    /**
     * Отправляет команду с CR и ждёт полный ответ до prompt '>'.
     * При таймауте/EOF сокет закрывается: дальнейшие команды запрещены до переподключения.
     */
    override suspend fun requestResult(
        command: String,
        timeoutMs: Long,
    ): TransportResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val activeSocket = socket
        if (activeSocket == null) {
            return@withContext TransportResult.Error(
                IOException("Адаптер не подключён"),
                "",
            )
        }
        if (!isConnected || handedOff) {
            return@withContext TransportResult.Error(
                readFailure ?: IOException("Соединение потеряно"),
                "",
            )
        }
        if (!channelSynced) {
            return@withContext TransportResult.Error(
                IOException("Канал ELM327 не синхронизирован"),
                "",
            )
        }

        val payload = (command.trim() + "\r").toByteArray(Charsets.US_ASCII)
        try {
            activeSocket.outputStream.write(payload)
            activeSocket.outputStream.flush()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            markUnsynced(activeSocket)
            return@withContext TransportResult.Error(error, "")
        }

        val builder = StringBuilder()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L

        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) {
                markUnsynced(activeSocket)
                return@withContext TransportResult.Timeout(builder.toString())
            }
            val waitMs = minOf(remaining / 1_000_000L, 100L).coerceAtLeast(1L)
            val value = try {
                incoming.poll(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                currentCoroutineContext().ensureActive()
                null
            } ?: continue

            if (value == EOF) {
                markUnsynced(activeSocket)
                readFailure?.let { return@withContext TransportResult.Error(it, builder.toString()) }
                return@withContext TransportResult.Eof(builder.toString())
            }
            val char = value.toChar()
            if (char == '>') {
                return@withContext TransportResult.Prompt(builder.toString())
            }
            builder.append(char)
        }
        @Suppress("UNREACHABLE_CODE")
        TransportResult.Error(IOException("Недостижимое состояние"), builder.toString())
    }

    private fun markUnsynced(activeSocket: BluetoothSocket) {
        channelSynced = false
        isConnected = false
        incoming.offer(EOF)
        runCatching { activeSocket.close() }
    }

    /** Закрывает сокет, останавливает поток чтения и очищает очередь входящих байтов. */
    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        isConnected = false
        channelSynced = false
        val current = socket
        socket = null
        runCatching { current?.close() }
        incoming.offer(EOF)
        readerThread?.let { thread ->
            runCatching { thread.join(300L) }
        }
        readerThread = null
        incoming.clear()
    }

    /** Запускает фоновый поток, который читает сокет и складывает байты в очередь. */
    @SuppressLint("MissingPermission")
    private fun startReader(activeSocket: BluetoothSocket) {
        val thread = Thread {
            val buffer = ByteArray(1024)
            try {
                while (isConnected) {
                    val read = activeSocket.inputStream.read(buffer)
                    if (read < 0) break
                    for (index in 0 until read) {
                        incoming.put(buffer[index].toInt() and 0xFF)
                    }
                }
            } catch (error: Exception) {
                if (socket === activeSocket && isConnected) readFailure = error
            } finally {
                if (socket === activeSocket) {
                    isConnected = false
                    channelSynced = false
                    incoming.offer(EOF)
                }
            }
        }
        thread.isDaemon = true
        thread.name = "elm327-reader"
        readerThread = thread
        thread.start()
    }

    /** Создаёт RFCOMM-сокет на канале 1 через скрытый метод для нестабильных адаптеров. */
    private fun createChannelOneSocket(device: BluetoothDevice): BluetoothSocket {
        val method = device.javaClass.getMethod(
            "createRfcommSocket",
            Int::class.javaPrimitiveType,
        )
        return method.invoke(device, 1) as BluetoothSocket
    }

    /** Выполняет connect в отдельном потоке, ограничивая ожидание таймаутом и закрывая сокет при просрочке. */
    @SuppressLint("MissingPermission")
    private fun connectWithTimeout(bluetoothSocket: BluetoothSocket, timeoutMs: Long) {
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit { bluetoothSocket.connect() }
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            runCatching { bluetoothSocket.close() }
            throw IOException("Таймаут подключения к адаптеру", error)
        } catch (error: ExecutionException) {
            throw (error.cause as? Exception ?: error)
        } finally {
            executor.shutdownNow()
        }
    }
}
