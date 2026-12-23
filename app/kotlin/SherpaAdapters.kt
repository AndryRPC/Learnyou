package com.k2fsa.sherpa.onnx

import java.util.Locale
import kotlin.math.sqrt

fun similitudCoseno(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size || a.isEmpty()) return 0f
    var dot = 0f; var na = 0f; var nb = 0f
    for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
    val d = sqrt(na) * sqrt(nb)
    return if (d > 0f) dot / d else 0f
}

fun traducirEntorno(etiqueta: String): String {
    val e = etiqueta.lowercase(Locale.ROOT)
    return when {
        e.contains("vehicle") || e.contains("car") || e.contains("bus") || e.contains("traffic") ||
            e.contains("engine") || e.contains("motorcycle") -> "En movimiento / vehiculo"
        e.contains("walk") || e.contains("footsteps") || e.contains("run") -> "Caminando (filtro bolsillo activo)"
        e.contains("music") || e.contains("singing") -> "Ambiente con musica"
        e.contains("television") -> "Audio de pantalla / TV"
        e.contains("keyboard") || e.contains("typing") || e.contains("mouse") -> "Oficina / computadora"
        else -> "Interior / entorno estable ($etiqueta)"
    }
}

class SherpaVadEngine(private val vad: Vad) : VadEngine {
    override fun isSpeech(samplesFloat: FloatArray): Boolean {
        vad.acceptWaveform(samplesFloat)
        while (!vad.empty()) vad.pop()
        return vad.isSpeechDetected()
    }
    override fun reset() { try { vad.reset() } catch (_: Throwable) {} }
}

class SherpaAsrEngine(private val recognizer: OfflineRecognizer) : AsrEngine {
    override fun transcribe(samplesFloat: FloatArray, sampleRate: Int): String {
        // Silencio en los bordes: sin el, el modelo omite palabras al inicio y al final del turno.
        // Probado con audio real del telefono: 600 ms al inicio recupera mas palabras que 300 ms
        // (27 de 37 palabras iniciales correctas contra 24 de 37, y 14 de 37 sin margen).
        val padInicio = sampleRate * 6 / 10
        val padFin = sampleRate * 3 / 10
        val conPad = FloatArray(padInicio + samplesFloat.size + padFin)
        samplesFloat.copyInto(conPad, padInicio)
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(conPad, sampleRate)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally { stream.release() }
    }
}

class SherpaSpeakerEngine(
    private val extractor: SpeakerEmbeddingExtractor,
    private val miVoz: FloatArray?,
    umbralVozInicial: Float,
    umbralPersonaInicial: Float
) : SpeakerEngine {
    @Volatile private var umbralVoz = umbralVozInicial
    @Volatile private var umbralPersona = umbralPersonaInicial
    private val centroides = ArrayList<FloatArray>()
    private val conteos = ArrayList<Int>()

    override fun actualizar(cfg: PipelineConfig) { umbralVoz = cfg.umbralVoz; umbralPersona = cfg.umbralPersona }

    override fun computeEmbedding(samplesFloat: FloatArray, sampleRate: Int): FloatArray? {
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samplesFloat, sampleRate)
            stream.inputFinished()
            return if (extractor.isReady(stream)) extractor.compute(stream) else null
        } finally { stream.release() }
    }

    override fun identify(embedding: FloatArray?): SpeakerMatch {
        if (embedding == null) return SpeakerMatch("sin_huella", 0f, 0)
        if (miVoz == null) return SpeakerMatch("sin_huella", 0f, asignarPersona(embedding))
        val sim = similitudCoseno(miVoz, embedding)
        if (sim >= umbralVoz) return SpeakerMatch("yo", sim, 0)
        return SpeakerMatch("otro", sim, asignarPersona(embedding))
    }

    private fun asignarPersona(emb: FloatArray): Int {
        var mejor = -1; var mejorSim = 0f
        for (i in centroides.indices) {
            val s = similitudCoseno(centroides[i], emb)
            if (s > mejorSim) { mejorSim = s; mejor = i }
        }
        if (mejor >= 0 && mejorSim >= umbralPersona) {
            val c = centroides[mejor]; val n = conteos[mejor]
            if (c.size == emb.size) for (k in c.indices) c[k] = (c[k] * n + emb[k]) / (n + 1)
            conteos[mejor] = n + 1
            return mejor + 1
        }
        if (centroides.size >= 8) return (if (mejor >= 0) mejor else 0) + 1
        centroides.add(emb.copyOf()); conteos.add(1)
        return centroides.size
    }
}

class SherpaTagEngine(
    private val tagging: AudioTagging,
    probEspecificaInicial: Float,
    probGenericaInicial: Float
) : EnvironmentTagEngine {
    @Volatile private var probEspecifica = probEspecificaInicial
    @Volatile private var probGenerica = probGenericaInicial

    override fun actualizar(cfg: PipelineConfig) { probEspecifica = cfg.tagProbEspecifica; probGenerica = cfg.tagProbGenerica }

    override fun classifyAmbient(samplesFloat: FloatArray, sampleRate: Int): List<SonidoDetectado> {
        val stream = tagging.createStream()
        val eventos = try {
            stream.acceptWaveform(samplesFloat, sampleRate)
            tagging.compute(stream, topK = 10)
        } finally { stream.release() }
        val pEsp = probEspecifica; val pGen = probGenerica
        val esp = ArrayList<SonidoDetectado>()
        val gen = ArrayList<SonidoDetectado>()
        val musica = ArrayList<SonidoDetectado>()
        for (ev in eventos) {
            if (ev.name in IGNORAR) continue
            if (ev.name in MUSICA_CLASES) {
                if (ev.prob >= pGen) musica.add(SonidoDetectado(ev.name, ev.prob))
            } else if (ev.name in GENERICOS) {
                if (ev.prob >= pGen) gen.add(SonidoDetectado(ev.name, ev.prob))
            } else if (ev.prob >= pEsp) {
                esp.add(SonidoDetectado(ev.name, ev.prob))
            }
        }
        // No permitir que un sonido especifico (p. ej. un golpe confundido con Horse/Clip-clop)
        // tape por completo la deteccion de musica en la misma ventana.
        val base = if (esp.isNotEmpty()) ArrayList(esp) else ArrayList(gen)
        for (m in musica) {
            if (base.none { it.nombre == m.nombre }) base.add(m)
        }
        return base.sortedByDescending { it.prob }.take(3)
    }

    companion object {
        val RUIDOSOS_CONFIRMACION = setOf(
            "Horse", "Clip-clop", "Patter", "Gallop", "Animal", "Livestock, farm animals, working animals"
        )
        val MUSICA_CLASES = setOf("Music", "Musical instrument", "Singing")
        private val IGNORAR = setOf(
            "Speech", "Silence", "Inside, small room", "Inside, large room or hall", "Inside, public space",
            "White noise", "Static", "Human voice", "Male speech, man speaking", "Female speech, woman speaking",
            "Child speech, kid speaking", "Conversation", "Narration, monologue", "Babbling",
            "Speech synthesizer", "Whispering"
        )
        private val GENERICOS = setOf(
            "Vehicle", "Animal", "Insect", "Domestic animals, pets", "Wild animals",
            "Livestock, farm animals, working animals", "Engine",
            "Motor vehicle (road)", "Mechanisms", "Tools", "Domestic sounds, home sounds",
            "Outside, urban or manmade", "Outside, rural or natural", "Environmental noise", "Noise", "Sounds of things"
        )
    }
}
