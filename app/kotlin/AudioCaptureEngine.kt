package com.k2fsa.sherpa.onnx

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AudioCaptureEngine(@Volatile var config: PipelineConfig) {
    val frameQueue = ArrayBlockingQueue<AudioFrame>(config.queueCapacityFrames)
    private val isRunning = AtomicBoolean(false)
    @Volatile private var captureThread: Thread? = null
    private val totalSamplesRead = AtomicLong(0L)
    private val totalFramesRead = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)
    @Volatile private var startNanos = 0L

    fun start(onError: (String) -> Unit) {
        if (!isRunning.compareAndSet(false, true)) return
        totalSamplesRead.set(0L); totalFramesRead.set(0L); droppedFrames.set(0L)
        frameQueue.clear()
        startNanos = System.nanoTime()
        val t = Thread({ bucleCaptura(onError) }, "Learnyou-AudioCapture")
        captureThread = t
        t.start()
    }

    @SuppressLint("MissingPermission")
    private fun bucleCaptura(onError: (String) -> Unit) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        val cfg = config
        val minBuf = AudioRecord.getMinBufferSize(cfg.sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { isRunning.set(false); onError("AudioRecord no soportado (minBuf=$minBuf)"); return }
        val bufferBytes = maxOf(minBuf * 4, 32768)
        var recorder: AudioRecord? = null
        try {
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, cfg.sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            recorder = r
            if (r.state != AudioRecord.STATE_INITIALIZED) { onError("No se pudo inicializar AudioRecord"); return }
            r.startRecording()
            val readBuffer = ShortArray(cfg.frameSamples)
            while (isRunning.get()) {
                val n = r.read(readBuffer, 0, readBuffer.size)
                if (n > 0) {
                    totalSamplesRead.addAndGet(n.toLong()); totalFramesRead.incrementAndGet()
                    val copia = if (n == readBuffer.size) readBuffer.clone() else readBuffer.copyOf(n)
                    if (!frameQueue.offer(AudioFrame(copia, System.currentTimeMillis()))) droppedFrames.incrementAndGet()
                    SonidoAmbiente.recibir(copia)
                    Refuerzo.recibir(copia)
                } else if (n < 0) { onError("Error de lectura en AudioRecord: codigo $n"); break }
            }
        } catch (se: SecurityException) {
            onError("Permiso RECORD_AUDIO denegado: ${se.message}")
        } catch (t: Throwable) {
            if (isRunning.get()) onError("Fallo en captura de audio: ${t.message}")
        } finally {
            val r2 = recorder
            try { if (r2 != null && r2.recordingState == AudioRecord.RECORDSTATE_RECORDING) r2.stop() } catch (_: Throwable) {}
            try { r2?.release() } catch (_: Throwable) {}
            isRunning.set(false)
        }
    }

    fun stop(): Boolean {
        isRunning.set(false)
        val t = captureThread
        if (t != null) { try { t.join(3000) } catch (_: InterruptedException) {} }
        captureThread = null
        return t == null || !t.isAlive
    }

    fun getDroppedAudioPercentage(): Float {
        val total = totalFramesRead.get()
        if (total == 0L) return 0f
        return droppedFrames.get().toFloat() / total.toFloat() * 100f
    }

    fun getCaptureLossPercentage(): Float {
        val elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0
        if (startNanos == 0L || elapsedSec < 5.0) return 0f
        val perdida = (1.0 - totalSamplesRead.get().toDouble() / (elapsedSec * config.sampleRate)) * 100.0
        return perdida.toFloat().coerceIn(0f, 100f)
    }
}
