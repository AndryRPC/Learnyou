package com.k2fsa.sherpa.onnx

interface VadEngine { fun isSpeech(samplesFloat: FloatArray): Boolean; fun reset() }
interface AsrEngine { fun transcribe(samplesFloat: FloatArray, sampleRate: Int): String }
interface SpeakerEngine {
    fun computeEmbedding(samplesFloat: FloatArray, sampleRate: Int): FloatArray?
    fun identify(embedding: FloatArray?): SpeakerMatch
    fun actualizar(cfg: PipelineConfig)
}
interface EnvironmentTagEngine {
    fun classifyAmbient(samplesFloat: FloatArray, sampleRate: Int): List<SonidoDetectado>
    fun actualizar(cfg: PipelineConfig)
}
