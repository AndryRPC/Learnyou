package com.k2fsa.sherpa.onnx

data class PipelineConfig(
    val sampleRate: Int = 16000,
    val frameSamples: Int = 512,
    val queueCapacityFrames: Int = 900,
    val preRollMs: Int = 350,
    val postRollMs: Int = 300,
    val useAgc: Boolean = true,
    val diagnosticMode: Boolean = false,
    val agcMax: Float = 9.5f,
    val agcObjetivo: Float = 0.075f,
    val compuertaMin: Float = 0.0065f,
    val durMinSegSec: Float = 0.40f,
    val minSpeakerEmbeddingMs: Int = 2000,
    val splitSpeakers: Boolean = false,
    val speakerSplitWindowMs: Int = 1400,
    val speakerChangeThreshold: Float = 0.40f,
    val umbralVoz: Float = 0.48f,
    val umbralPersona: Float = 0.50f,
    val tagProbEspecifica: Float = 0.30f,
    val tagProbGenerica: Float = 0.45f,
    val tagCooldownMs: Long = 15000L,
    val tagVentanaSeg: Int = 2,
    val maxSegmentSec: Int = 15
)

class AudioFrame(val samples: ShortArray, val timestampMs: Long)
data class AcousticMetrics(val rmsDb: Float, val peakNormalized: Float, val speechRateCharsPerSec: Float, val durationSec: Float)
data class SonidoDetectado(val nombre: String, val prob: Float)
data class SpeakerMatch(val hablante: String, val similitud: Float, val persona: Int)

data class EventoColaLocal(
    val uuid: String, val tipo: String, val hablante: String, val confianzaHablante: Float,
    val persona: Int, val texto: String?, val sonidos: List<String>, val entorno: String,
    val metricasJson: String, val creadoEnIso: String
)

data class FilaCola(val rowId: Long, val uuid: String, val payload: String)

interface LocalQueueStorage {
    fun obtenerPendientes(limite: Int): List<FilaCola>
    fun marcarSincronizado(rowId: Long)
    fun marcarSincronizados(rowIds: List<Long>) { for (id in rowIds) marcarSincronizado(id) }
    fun marcarErrorPermanente(rowId: Long, detalle: String)
    fun registrarReintento(rowId: Long)
    fun registrarReintentos(rowIds: List<Long>) { for (id in rowIds) registrarReintento(id) }
    fun contarPendientes(): Int
    fun contarErrores(): Int
}

interface PipelineListener {
    fun onEvento(evento: EventoColaLocal)
    fun onEstado(texto: String)
    fun onVozActiva(activa: Boolean)
    fun onEntorno(entorno: String)
    fun onAgc(ganancia: Float, ruidoEtiqueta: String)
}
