package com.example.worker

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays a loud, unmistakable alarm siren (`USAGE_ALARM`) + strong rhythmic vibration
 * when a small channel (<= 5,000 subscribers) achieves a breakout viral video.
 * Auto-stops after 18 seconds or immediately when dismissed by the user.
 */
class BreakoutAlarmPlayer(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaPlayer: MediaPlayer? = null
    private var synthTrack: AudioTrack? = null
    private var alarmJob: Job? = null

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun startSiren() {
        stopSiren()
        alarmJob = scope.launch {
            startVibration()
            val playedRingtone = tryStartSystemAlarmRingtone()
            if (!playedRingtone) {
                playSynthesizedSiren(maxDurationMs = AUTO_STOP_MS)
                stopVibration()
                return@launch
            }
            delay(AUTO_STOP_MS)
            stopSiren()
        }
    }

    fun stopSiren() {
        alarmJob?.cancel()
        alarmJob = null
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching {
            synthTrack?.stop()
            synthTrack?.release()
        }
        synthTrack = null
        stopVibration()
    }

    private fun tryStartSystemAlarmRingtone(): Boolean {
        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return false

        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(context, alarmUri)
                isLooping = true
                setVolume(1.0f, 1.0f)
                prepare()
                start()
            }
            mediaPlayer = player
            true
        } catch (_: Exception) {
            runCatching { mediaPlayer?.release() }
            mediaPlayer = null
            false
        }
    }

    /**
     * Synthesized dual-frequency siren fallback (880Hz <-> 1320Hz) so the alarm ALWAYS screams
     * loudly even on emulators/devices without a configured alarm ringtone file.
     */
    private suspend fun CoroutineScope.playSynthesizedSiren(maxDurationMs: Long) {
        val sampleRate = 22_050
        val chunkMs = 200
        val numSamples = sampleRate * chunkMs / 1000
        val buffer = ShortArray(numSamples)
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(numSamples * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        synthTrack = track
        runCatching { track.play() }

        val startedAt = System.currentTimeMillis()
        var high = true
        var phase = 0.0
        try {
            while (isActive && (System.currentTimeMillis() - startedAt) < maxDurationMs) {
                val freq = if (high) 1280.0 else 860.0
                val step = 2.0 * PI * freq / sampleRate
                for (i in buffer.indices) {
                    buffer[i] = (sin(phase) * 28_000.0).toInt().toShort()
                    phase += step
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI
                }
                track.write(buffer, 0, buffer.size)
                high = !high
            }
        } finally {
            runCatching {
                track.stop()
                track.release()
            }
            if (synthTrack === track) synthTrack = null
        }
    }

    private fun startVibration() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val pattern = longArrayOf(0, 600, 180, 600, 180, 800, 300)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, 0)
            }
        }
    }

    private fun stopVibration() {
        runCatching { vibrator?.cancel() }
    }

    companion object {
        private const val AUTO_STOP_MS = 18_000L
    }
}
