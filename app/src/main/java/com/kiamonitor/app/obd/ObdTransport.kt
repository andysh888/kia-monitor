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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

interface ObdTransport {
    val isConnected: Boolean

    /** Устанавливает соединение с устройством и возвращает результат операции. */
    suspend fun connect(device: BluetoothDevice): Result<Unit>

    /** Отправляет команду и ждёт ответ адаптера с заданным таймаутом. */
    suspend fun request(command: String, timeoutMs: Long): String

    /** Закрывает соединение и освобождает ресурсы. */
    suspend fun disconnect()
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
    override var isConnected: Boolean = false
        private set

    private val incoming = LinkedBlockingQueue<Int>()
    private var readerThread: Thread? = null

    /** Подключается по SPP, перебирая несколько способов открытия RFCOMM-канала. */
    @SuppressLint("MissingPermission")
    override suspend fun connect(device: BluetoothDevice): Result<Unit> = withContext(Dispatchers.IO) {
        disconnect()

        runCatching { adapter.cancelDiscovery() }

        val attempts: List<() -> BluetoothSocket> = listOf(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            { createChannelOneSocket(device) },
        )

        var lastError: Exception? = null
        for (attempt in attempts) {
            var candidate: BluetoothSocket? = null
            try {
                candidate = attempt()
                connectWithTimeout(candidate, 15000L)
                socket = candidate
                isConnected = true
                startReader(candidate)
                return@withContext Result.success(Unit)
            } catch (error: Exception) {
                lastError = error
                runCatching { candidate?.close() }
            }
        }

        isConnected = false
        Result.failure(lastError ?: IOException("Не удалось открыть RFCOMM-канал"))
    }

    /** Отправляет команду с CR и собирает ответ до символа '>' или истечения таймаута. */
    override suspend fun request(command: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val activeSocket = socket ?: throw IOException("Адаптер не подключён")
        if (!isConnected) throw IOException("Соединение потеряно")

        incoming.clear()
        val payload = (command.trim() + "\r").toByteArray(Charsets.US_ASCII)
        activeSocket.outputStream.write(payload)
        activeSocket.outputStream.flush()

        val builder = StringBuilder()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L

        while (isActive) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) break
            val waitMs = minOf(remaining / 1_000_000L, 100L).coerceAtLeast(1L)
            val value = incoming.poll(waitMs, TimeUnit.MILLISECONDS) ?: continue
            if (value == EOF) break
            val char = value.toChar()
            if (char == '>') break
            builder.append(char)
        }

        builder.toString()
    }

    /** Закрывает сокет, останавливает поток чтения и очищает очередь входящих байтов. */
    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        isConnected = false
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
            } catch (_: Exception) {
                isConnected = false
            } finally {
                isConnected = false
                incoming.offer(EOF)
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
