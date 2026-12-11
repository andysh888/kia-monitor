/*
 * Воспроизведение пользовательских оповещений.
 * Содержит синглтон AlertPlayer, который проигрывает системный сигнал будильника,
 * озвучивает сообщения через TextToSpeech (русский язык) и умеет всё останавливать.
 */
package com.kiamonitor.app.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.speech.tts.TextToSpeech
import java.util.Locale

object AlertPlayer {

    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null

    /** Проигрывает звук будильника (или уведомления), предварительно остановив предыдущий. */
    fun play(context: Context) {
        stopPlayer()

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return

        runCatching {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(context, uri)
                isLooping = false
                prepare()
                start()
            }
        }
    }

    /**
     * Озвучивает текст по-русски через TextToSpeech.
     * @param context контекст для создания движка синтеза речи
     * @param text произносимый текст
     */
    fun speak(context: Context, text: String) {
        stopSpeech()

        val engine = TextToSpeech(context.applicationContext) { status ->
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            runCatching {
                tts?.language = Locale("ru", "RU")
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "kia-monitor-alert")
            }
        }
        tts = engine
    }

    /** Останавливает и звук, и речь. */
    fun stop() {
        stopPlayer()
        stopSpeech()
    }

    /** Останавливает текущую речь и освобождает движок TextToSpeech. */
    fun stopSpeech() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
    }

    /** Останавливает и освобождает MediaPlayer, если он был создан. */
    private fun stopPlayer() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }
}
