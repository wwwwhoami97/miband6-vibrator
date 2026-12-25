package com.miband6.vibrator.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi

/**
 * 使用 MediaProjection + AudioPlaybackCapture 捕获本机正在播放的应用声音。
 * 仅支持 Android 10 (API 29) 及以上。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class AudioCaptureEngine(
    private val projection: MediaProjection,
    private val onUpdate: (AudioUpdate) -> Unit,
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null
    @Volatile
    private var record: AudioRecord? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "MiBandAudioCapture").apply { start() }
    }

    fun stop() {
        running = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
            }
        }
        thread = null
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
    }

    private fun runLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val sampleRate = 48000
        var rec: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                throw IllegalStateException("音频参数不受支持（minBufferSize=$minBuf）")
            }
            val bufferBytes = maxOf(minBuf * 2, FRAMES * 2 * 4)
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            rec = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord 初始化失败（state=${rec.state}）")
            }
            record = rec
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord 未能开始录制（recordingState=${rec.recordingState}）")
            }
            val analyzer = AudioAnalyzer(sampleRate)
            val samples = ShortArray(FRAMES)
            while (running) {
                val n = rec.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_DEAD_OBJECT) {
                        throw IllegalStateException("音频读取失败（code=$n）")
                    }
                    continue
                }
                val update = analyzer.analyze(
                    samples,
                    n,
                    AudioReactiveBus.sensitivity,
                    SystemClock.elapsedRealtime(),
                )
                if (running) onUpdate(update)
            }
        } catch (e: Exception) {
            if (running) {
                AudioReactiveBus.errors.tryEmit(
                    "系统音频捕获失败: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        } finally {
            running = false
            try {
                rec?.stop()
            } catch (_: Exception) {
            }
            try {
                rec?.release()
            } catch (_: Exception) {
            }
            if (record === rec) record = null
        }
    }

    companion object {
        private const val FRAMES = 1024
    }
}
