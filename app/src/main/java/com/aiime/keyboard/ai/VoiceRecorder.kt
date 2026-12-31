package com.aiime.keyboard.ai

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.aiime.keyboard.Diag
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * 极简录音器：16kHz / 16bit / 单声道 PCM，停止时补 WAV 头。
 *
 * 智谱 ASR 只收 wav/mp3、≤30 秒、≤25MB；16k 单声道 30 秒约 960KB，安全。
 * 用 AudioRecord 而不是 MediaRecorder，是为了直接拿到 PCM 方便自己封 WAV。
 */
class VoiceRecorder {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val MAX_SECONDS = 30
        /** 超过约 4 秒缓冲时重建 ByteArrayOutputStream，避免长期占住峰值数组 */
        private const val MAX_PCM_BUFFER_BYTES = SAMPLE_RATE * 2 * 4

        /** 给裸 PCM 加 44 字节 WAV 头 */
        fun toWav(pcmData: ByteArray): ByteArray {
            val channels = 1
            val bitsPerSample = 16
            val byteRate = SAMPLE_RATE * channels * bitsPerSample / 8
            val out = ByteArray(44 + pcmData.size)
            ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte())
                put('I'.code.toByte())
                put('F'.code.toByte())
                put('F'.code.toByte())
                putInt(36 + pcmData.size)
                put('W'.code.toByte())
                put('A'.code.toByte())
                put('V'.code.toByte())
                put('E'.code.toByte())
                put('f'.code.toByte())
                put('m'.code.toByte())
                put('t'.code.toByte())
                put(' '.code.toByte())
                putInt(16)
                putShort(1)
                putShort(channels.toShort())
                putInt(SAMPLE_RATE)
                putInt(byteRate)
                putShort((channels * bitsPerSample / 8).toShort())
                putShort(bitsPerSample.toShort())
                put('d'.code.toByte())
                put('a'.code.toByte())
                put('t'.code.toByte())
                put('a'.code.toByte())
                putInt(pcmData.size)
            }
            System.arraycopy(pcmData, 0, out, 44, pcmData.size)
            return out
        }
    }

    private class RecordSession(val record: AudioRecord) {
        val released = AtomicBoolean(false)
        val releaseDeferred = AtomicBoolean(false)
        @Volatile
        var worker: Thread? = null
    }

    private val stateLock = Any()
    private var session: RecordSession? = null

    @Volatile
    private var stopped = true

    @Volatile
    private var startedAt = 0L

    private var pcm = ByteArrayOutputStream()

    /** 当前累计但还没被取走的音频（分段识别时按段取走） */
    private val lock = Any()

    /** 当前这一段里的峰值音量；取走/丢弃后清零，用来识别「整段都是静音」 */
    private var chunkPeak = 0f

    /** 最近一帧的音量（0f~1f），用于判断说话还是停顿 */
    @Volatile
    var level: Float = 0f
        private set

    val isRecording: Boolean get() = !stopped

    /** 已录制毫秒数，用于 UI 显示或超时判断 */
    val elapsedMs: Long
        get() {
            val start = startedAt
            return if (start == 0L) 0 else System.currentTimeMillis() - start
        }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        synchronized(stateLock) {
            if (!stopped) return true
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        val bufferSize = minBuf * 4

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull() ?: return false

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }

        val newSession = RecordSession(rec)
        synchronized(lock) {
            resetPcmLocked()
            chunkPeak = 0f
        }
        level = 0f
        synchronized(stateLock) {
            if (!stopped) {
                rec.release()
                return true
            }
            stopped = false
            startedAt = System.currentTimeMillis()
            session = newSession
        }
        runCatching { rec.startRecording() }.onFailure {
            Diag.e("recorder start failed", it)
            synchronized(stateLock) {
                if (session === newSession) {
                    session = null
                    stopped = true
                    startedAt = 0L
                }
            }
            if (newSession.released.compareAndSet(false, true)) {
                runCatching { rec.release() }
            }
            return false
        }

        val workerThread = thread(start = false, name = "voice-recorder", isDaemon = true) {
            val buf = ByteArray(bufferSize)
            try {
                while (!stopped) {
                    val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (n > 0) {
                        val rmsLevel = rms(buf, n)
                        level = rmsLevel
                        val wrote = synchronized(lock) {
                            if (stopped) return@synchronized false
                            pcm.write(buf, 0, n)
                            if (rmsLevel > chunkPeak) chunkPeak = rmsLevel
                            true
                        }
                        if (!wrote) break
                    } else if (n < 0) {
                        break
                    }
                    if (elapsedMs >= MAX_SECONDS * 1000L) break
                }
            } finally {
                val ownedByWorker = synchronized(stateLock) {
                    if (session === newSession) {
                        session = null
                        stopped = true
                        startedAt = 0L
                        true
                    } else {
                        false
                    }
                }
                if (ownedByWorker || newSession.releaseDeferred.get()) {
                    runCatching { rec.stop() }
                    if (newSession.released.compareAndSet(false, true)) {
                        runCatching { rec.release() }
                    }
                }
            }
        }
        val shouldStart = synchronized(stateLock) {
            if (session === newSession) {
                newSession.worker = workerThread
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            workerThread.start()
        }
        return true
    }

    /** 停止录音并返回剩余裸 PCM；没有有效音频时返回 null。 */
    fun stop(): ByteArray? {
        stopAndWait()
        val data = synchronized(lock) {
            val bytes = pcm.toByteArray()
            resetPcmLocked()
            chunkPeak = 0f
            bytes
        }
        // 少于 0.1 秒基本是误触
        if (data.size < SAMPLE_RATE / 10 * 2) return null
        return data
    }

    /**
     * 取走当前累积的 PCM 并清空，用于分段识别。
     * 少于 0.25 秒返回 null，避免把噪声当语音传上去。
     *
     * 注意：不按音量丢弃。实测这台设备的归一化音量只有 0.0002~0.005 量级，
     * 按时长判断够用；按音量判断会把用户正常说话整段扔掉。
     */
    fun takeChunk(): ByteArray? {
        synchronized(lock) {
            if (pcm.size() < SAMPLE_RATE / 4 * 2) return null
            val bytes = pcm.toByteArray()
            resetPcmLocked()
            chunkPeak = 0f
            return bytes
        }
    }

    private fun resetPcmLocked() {
        if (pcm.size() > MAX_PCM_BUFFER_BYTES) {
            pcm = ByteArrayOutputStream()
        } else {
            pcm.reset()
        }
    }

    private fun stopAndWait() {
        val active = synchronized(stateLock) {
            val current = session
            session = null
            stopped = true
            startedAt = 0L
            current
        } ?: return

        val rec = active.record
        val th = active.worker
        runCatching { rec.stop() }
        if (th != null && th !== Thread.currentThread()) {
            runCatching { th.join(1000) }
        }
        if (th == null || th === Thread.currentThread() || !th.isAlive) {
            if (active.released.compareAndSet(false, true)) {
                runCatching { rec.release() }
            }
        } else {
            // 极端情况下 read() 未能及时退出：交给 worker finally 释放，避免 native 崩溃
            active.releaseDeferred.set(true)
            if (!th.isAlive && active.released.compareAndSet(false, true)) {
                runCatching { rec.release() }
            }
        }
    }

    private fun rms(buf: ByteArray, len: Int): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < len) {
            val sample = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()
            val v = sample.toDouble()
            sum += v * v
            i += 2
        }
        val count = (len / 2).coerceAtLeast(1)
        return (sqrt(sum / count) / 32768.0).toFloat()
    }

    fun cancel() {
        stopAndWait()
        synchronized(lock) {
            resetPcmLocked()
            chunkPeak = 0f
        }
        level = 0f
    }

}
