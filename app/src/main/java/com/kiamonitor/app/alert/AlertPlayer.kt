/*
 * Воспроизведение звука уведомлений о прожиге.
 * Использует предзагруженный короткий mp3 из res/raw через SoundPool,
 * чтобы звук начинался без задержки на инициализацию синтеза речи.
 */
package com.kiamonitor.app.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import com.kiamonitor.app.R

object AlertPlayer {

    private var soundPool: SoundPool? = null
    private var soundId = 0
    private var loaded = false
    private var pendingPlay = false
    private var streamId = 0

    /** Загружает звук прожига заранее; вызывается при старте сервиса. */
    @Synchronized
    fun init(context: Context) {
        if (soundPool != null) return

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val pool = SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(attributes)
            .build()
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                soundId = sampleId
                loaded = true
                if (pendingPlay) {
                    pendingPlay = false
                    playLoaded()
                }
            }
        }
        soundId = pool.load(context.applicationContext, R.raw.proghig, 1)
        soundPool = pool
    }

    /** Проигрывает звук прожига; при первом вызове догружает mp3. */
    @Synchronized
    fun playRegen(context: Context) {
        if (soundPool == null) init(context)
        if (!loaded) {
            pendingPlay = true
            return
        }
        playLoaded()
    }

    /** Останавливает текущее воспроизведение. */
    @Synchronized
    fun stop() {
        if (streamId != 0) {
            runCatching { soundPool?.stop(streamId) }
            streamId = 0
        }
    }

    /** Освобождает SoundPool при остановке сервиса. */
    @Synchronized
    fun release() {
        runCatching { soundPool?.release() }
        soundPool = null
        soundId = 0
        loaded = false
        pendingPlay = false
        streamId = 0
    }

    private fun playLoaded() {
        val pool = soundPool ?: return
        streamId = pool.play(soundId, 1f, 1f, 1, 0, 1f)
    }
}
