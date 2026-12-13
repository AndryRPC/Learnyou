package com.k2fsa.sherpa.onnx

import android.content.Context

class PipelineController(
    context: Context,
    initialConfig: PipelineConfig,
    vadEngine: VadEngine,
    asrEngine: AsrEngine,
    speakerEngine: SpeakerEngine,
    envTagEngine: EnvironmentTagEngine,
    listener: PipelineListener
) {
    private val captureEngine = AudioCaptureEngine(initialConfig)
    private val processor = SpeechPipelineProcessor(
        context.applicationContext, captureEngine, vadEngine, asrEngine, speakerEngine, envTagEngine, listener
    )

    fun start(onError: (String) -> Unit) { processor.start(); captureEngine.start(onError) }

    fun stop(): Boolean {
        val capturaOk = captureEngine.stop()
        val procesoOk = processor.stop()
        return capturaOk && procesoOk
    }

    fun actualizarConfig(nueva: PipelineConfig) { if (captureEngine.config != nueva) captureEngine.config = nueva }

    fun volcarMetricas() {
        MetricasGlobales.perdidaCaptura = captureEngine.getCaptureLossPercentage()
        MetricasGlobales.colaDescartada = captureEngine.getDroppedAudioPercentage()
        MetricasGlobales.colaAudio = captureEngine.frameQueue.size
        MetricasGlobales.rtfSuavizado = processor.lastAsrRtf
    }

    fun resumenMetricas(): String = String.format(
        java.util.Locale.US, "Perdido: %.1f%% | Cola descartada: %.1f%% | RTF ASR: %.2f | Cola audio: %d",
        captureEngine.getCaptureLossPercentage(), captureEngine.getDroppedAudioPercentage(),
        processor.lastAsrRtf, captureEngine.frameQueue.size
    )
}
