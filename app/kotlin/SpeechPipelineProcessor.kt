package com.k2fsa.sherpa.onnx

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

class SpeechPipelineProcessor(
    private val context: Context,
    private val captureEngine: AudioCaptureEngine,
    private val vadEngine: VadEngine,
    private val asrEngine: AsrEngine,
    private val speakerEngine: SpeakerEngine,
    private val envTagEngine: EnvironmentTagEngine,
    private val listener: PipelineListener
) {
    private class PiezaAudio(val offset: Int, val muestras: FloatArray)

    private val isRunning = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private val alphaHighPass = 0.9409f
    private var prevHpInput = 0f
    private var prevHpOutput = 0f
    private var pisoRuido = 0.0035f
    private var gananciaActual = 1.0f
    private var vadActivaPrevia = false

    @Volatile private var lastEnvironmentTag: String = "Interior / esperando audio"
    @Volatile private var lastEnvironmentTsMs = 0L
    @Volatile var lastAsrRtf: Float = 0f
        private set
    @Volatile private var asrOcupado = false
    @Volatile private var hablaEnVentanaTag = false
    private var lastSpeaker = SpeakerMatch("sin_huella", 0f, 0)
    private var lastSpeakerTsMs = 0L

    // Telemetria de la deteccion de sonidos: cuantas ventanas se analizaron y por que se descartaron.
    private val tagVentanas = AtomicInteger(0)
    private val tagDescRms = AtomicInteger(0)
    private val tagDescCola = AtomicInteger(0)
    private val tagDescAsr = AtomicInteger(0)
    private val tagConVoz = AtomicInteger(0)

    private val ejecutorTags = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(2),
        ThreadFactory { r -> val t = Thread(r, "Learnyou-Tags"); t.priority = Thread.MIN_PRIORITY; t },
        RejectedExecutionHandler { _, _ ->
            tagDescCola.incrementAndGet()
            MetricasGlobales.tagDescCola.incrementAndGet()
        }
    )
    // Cola dedicada para ASR: desacopla la decodificacion lenta del hilo de captura/VAD.
    private val ejecutorAsr = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(8),
        ThreadFactory { r -> Thread(r, "Learnyou-ASR") },
        RejectedExecutionHandler { _, _ -> MetricasGlobales.asrDescCola.incrementAndGet() }
    )
    private val ultimoSonidoTs = HashMap<String, Long>()
    private var pendientesRuidosos = HashSet<String>()

    fun start() {
        if (!isRunning.compareAndSet(false, true)) return
        val t = Thread({ bucle() }, "Learnyou-SpeechProcessor")
        workerThread = t
        t.start()
    }

    fun stop(): Boolean {
        isRunning.set(false)
        val t = workerThread
        if (t != null) { t.interrupt(); try { t.join(5000) } catch (_: InterruptedException) {} }
        ejecutorAsr.shutdownNow()
        ejecutorTags.shutdownNow()
        try { ejecutorAsr.awaitTermination(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        try { ejecutorTags.awaitTermination(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        workerThread = null
        return (t == null || !t.isAlive) && ejecutorTags.isTerminated && ejecutorAsr.isTerminated
    }

    private fun bucle() {
        val cfg0 = captureEngine.config
        val sr = cfg0.sampleRate
        val frameMs = maxOf(1, cfg0.frameSamples * 1000 / sr)
        val preRoll = ArrayDeque<FloatArray>()
        val preRollRaw = ArrayDeque<FloatArray>()
        val activos = ArrayList<FloatArray>()
        val activosRaw = ArrayList<FloatArray>()
        var enHabla = false
        var segInicioMs = 0L
        var cfgAplicada: PipelineConfig? = null
        var tagBuf = FloatArray(sr * maxOf(1, cfg0.tagVentanaSeg))
        var tagPos = 0

        while (isRunning.get() && !Thread.currentThread().isInterrupted) {
            val cfg = captureEngine.config
            if (cfg !== cfgAplicada) {
                try { speakerEngine.actualizar(cfg); envTagEngine.actualizar(cfg) } catch (_: Throwable) {}
                cfgAplicada = cfg
                val tam = sr * maxOf(1, cfg.tagVentanaSeg)
                if (tagBuf.size != tam) { tagBuf = FloatArray(tam); tagPos = 0 }
            }
            val maxPreFrames = maxOf(0, cfg.preRollMs / frameMs)
            val maxSegFrames = maxOf(10, cfg.maxSegmentSec * 1000 / frameMs)

            val frame: AudioFrame? = try {
                captureEngine.frameQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) { null }
            if (frame == null) continue

            val crudos = FloatArray(frame.samples.size) { i -> frame.samples[i] / 32768.0f }
            val filtrados = aplicarFiltroPasaAltos(crudos)
            val voz = if (cfg.useAgc) actualizarAgcYProcesar(filtrados, vadActivaPrevia, cfg) else sinAgc(filtrados, vadActivaPrevia)

            val hablaAhora = vadEngine.isSpeech(voz)
            vadActivaPrevia = hablaAhora
            if (hablaAhora) hablaEnVentanaTag = true
            listener.onVozActiva(hablaAhora)

            for (v in crudos) { if (tagPos < tagBuf.size) tagBuf[tagPos++] = v }
            if (tagPos >= tagBuf.size) {
                if (lastAsrRtf < 1.8f) {
                    if (calcularRms(tagBuf) >= 0.004f) {
                        val copia = tagBuf.copyOf()
                        val conVoz = hablaEnVentanaTag
                        tagVentanas.incrementAndGet()
                        MetricasGlobales.tagVentanas.incrementAndGet()
                        ejecutorTags.execute { clasificarSonidos(copia, sr, conVoz) }
                    } else {
                        tagDescRms.incrementAndGet()
                        MetricasGlobales.tagDescRms.incrementAndGet()
                    }
                } else {
                    tagDescAsr.incrementAndGet()
                    MetricasGlobales.tagDescAsr.incrementAndGet()
                }
                hablaEnVentanaTag = false
                tagPos = 0
            }

            if (hablaAhora) {
                if (!enHabla) {
                    enHabla = true
                    activos.clear()
                    activosRaw.clear()
                    while (preRoll.isNotEmpty()) activos.add(preRoll.removeFirst())
                    while (preRollRaw.isNotEmpty()) activosRaw.add(preRollRaw.removeFirst())
                    segInicioMs = frame.timestampMs - activos.size.toLong() * frameMs
                }
                activos.add(voz)
                if (cfg.diagnosticMode) activosRaw.add(crudos)
                if (activos.size >= maxSegFrames) {
                    val ventana = minOf(activos.size - 1, maxOf(1, 3000 / frameMs))
                    var mejorIdx = activos.size - 1
                    var mejorRms = Float.MAX_VALUE
                    for (k in (activos.size - ventana) until activos.size) {
                        val r = calcularRms(activos[k])
                        if (r < mejorRms) { mejorRms = r; mejorIdx = k }
                    }
                    val corte = mejorIdx + 1
                    val parte = ArrayList<FloatArray>(activos.subList(0, corte))
                    val resto = ArrayList<FloatArray>(activos.subList(corte, activos.size))
                    val parteRaw = if (cfg.diagnosticMode && activosRaw.size == activos.size) {
                        ArrayList<FloatArray>(activosRaw.subList(0, corte))
                    } else null
                    val restoRaw = if (cfg.diagnosticMode && activosRaw.size == activos.size) {
                        ArrayList<FloatArray>(activosRaw.subList(corte, activosRaw.size))
                    } else null
                    cerrarSegmento(parte, parteRaw, segInicioMs, frameMs, cfg)
                    activos.clear(); activos.addAll(resto)
                    activosRaw.clear(); if (restoRaw != null) activosRaw.addAll(restoRaw)
                    segInicioMs += corte.toLong() * frameMs
                }
            } else {
                if (enHabla) {
                    activos.add(voz)
                    if (cfg.diagnosticMode) activosRaw.add(crudos)
                    val rawCopia = if (cfg.diagnosticMode && activosRaw.size == activos.size) ArrayList(activosRaw) else null
                    cerrarSegmento(ArrayList(activos), rawCopia, segInicioMs, frameMs, cfg)
                    activos.clear(); activosRaw.clear(); enHabla = false; preRoll.clear(); preRollRaw.clear()
                } else if (maxPreFrames > 0) {
                    while (preRoll.size >= maxPreFrames) preRoll.removeFirst()
                    preRoll.addLast(voz)
                    if (cfg.diagnosticMode) {
                        while (preRollRaw.size >= maxPreFrames) preRollRaw.removeFirst()
                        preRollRaw.addLast(crudos)
                    } else if (preRollRaw.isNotEmpty()) preRollRaw.clear()
                }
            }
        }
    }

    private fun cerrarSegmento(frames: List<FloatArray>, rawFrames: List<FloatArray>?, startMs: Long, frameMs: Int, cfg: PipelineConfig) {
        try {
            val umbralSilencio = (pisoRuido * gananciaActual * 1.30f).coerceAtLeast(cfg.compuertaMin)
            val postFrames = maxOf(1, cfg.postRollMs / frameMs)
            var colaSilencio = 0
            var i = frames.size - 1
            while (i >= 0 && calcularRms(frames[i]) < umbralSilencio) { colaSilencio++; i-- }
            var fin = frames.size
            if (colaSilencio > postFrames) fin = frames.size - (colaSilencio - postFrames)
            if (fin <= 0) return
            val muestras = unir(frames, fin)
            if (muestras.size < (cfg.sampleRate * cfg.durMinSegSec).toInt()) return
            if (calcularRms(muestras) < umbralSilencio) return
            val rawMuestras = if (rawFrames != null && rawFrames.size >= fin) unir(rawFrames, fin) else null
            ejecutorAsr.execute {
                try { procesarSegmento(muestras, rawMuestras, startMs, cfg) }
                catch (t: Throwable) {
                    asrOcupado = false
                    listener.onEstado("Error procesando turno: ${t.message}")
                }
            }
        } catch (t: Throwable) {
            asrOcupado = false
            listener.onEstado("Error procesando turno: ${t.message}")
        }
    }

    private fun entornoVigente(): String =
        if (System.currentTimeMillis() - lastEnvironmentTsMs > 60_000L) "Interior / sin evento reciente" else lastEnvironmentTag

    private fun procesarSegmento(samples: FloatArray, rawSamples: FloatArray?, startMs: Long, cfg: PipelineConfig) {
        val sr = cfg.sampleRate
        val piezas = if (cfg.splitSpeakers) dividirPorHablante(samples, cfg) else listOf(PiezaAudio(0, samples))
        for (pieza in piezas) {
            if (!isRunning.get()) return
            val muestras = pieza.muestras
            val rawPieza = if (rawSamples != null && pieza.offset + muestras.size <= rawSamples.size) {
                rawSamples.copyOfRange(pieza.offset, pieza.offset + muestras.size)
            } else null
            val durSec = muestras.size.toFloat() / sr
            val inicioMs = startMs + pieza.offset * 1000L / sr
            val finMs = inicioMs + (durSec * 1000f).toLong()
            val match = resolverHablante(muestras, durSec, finMs, cfg)

            listener.onEstado("Transcribiendo (${match.hablante})...")
            asrOcupado = true
            val t0 = System.nanoTime()
            val texto = try { asrEngine.transcribe(muestras, sr).trim() } catch (_: Throwable) { "" }
            asrOcupado = false
            val decodeMs = (System.nanoTime() - t0) / 1_000_000L
            val rtf = if (durSec > 0f) (decodeMs / 1000f) / durSec else 0f
            lastAsrRtf = if (lastAsrRtf == 0f) rtf else lastAsrRtf * 0.6f + rtf * 0.4f

            val eventoUuid = UUID.randomUUID().toString()
            if (cfg.diagnosticMode) {
                // Enviar audio crudo sin AGC al Laboratorio cuando este disponible para no sesgar comparaciones.
                val paraLab = rawPieza ?: muestras
                val usaAgcLab = if (rawPieza != null) false else cfg.useAgc
                guardarDiagnostico(paraLab, cfg, usaAgcLab, durSec, decodeMs, rtf, match, texto, eventoUuid)
            }

            val valido = esTranscripcionValida(texto)
            MetricasGlobales.registrarTurno(TurnoMetrica(horaCorta(), durSec, decodeMs, rtf, match.hablante, match.persona, valido, texto))
            if (!valido) { listener.onEstado("Escuchando todo..."); continue }

            val m = extraerMetricas(muestras, texto, durSec)
            val mj = JSONObject()
            mj.put("rms_db", fin(m.rmsDb)); mj.put("peak", fin(m.peakNormalized))
            mj.put("chars_sec", fin(m.speechRateCharsPerSec)); mj.put("dur_s", fin(durSec))
            mj.put("rtf", fin(rtf)); mj.put("agc", cfg.useAgc); mj.put("persona", match.persona)
            mj.put("decode_ms", decodeMs)
            mj.put("seg_max_s", cfg.maxSegmentSec)
            mj.put("split", cfg.splitSpeakers)
            mj.put("modelo", "fastconformer-es-1424")
            try {
                val perdida = captureEngine.getCaptureLossPercentage().toDouble()
                val descartada = captureEngine.getDroppedAudioPercentage().toDouble()
                mj.put("perdida_pct", if (perdida.isNaN() || perdida.isInfinite()) 0.0 else perdida)
                mj.put("cola_desc_pct", if (descartada.isNaN() || descartada.isInfinite()) 0.0 else descartada)
            } catch (_: Throwable) {}

            listener.onEvento(EventoColaLocal(
                uuid = eventoUuid, tipo = "voz", hablante = match.hablante,
                confianzaHablante = match.similitud, persona = match.persona, texto = texto,
                sonidos = emptyList(), entorno = entornoVigente(), metricasJson = mj.toString(),
                creadoEnIso = isoDesdeMs(inicioMs)
            ))
            val pct = (match.similitud * 100).toInt().coerceAtLeast(0)
            listener.onEstado("Ultimo turno (${match.hablante} $pct%) registrado")
        }
    }

    private fun resolverHablante(muestras: FloatArray, durSec: Float, finMs: Long, cfg: PipelineConfig): SpeakerMatch {
        if (durSec < cfg.minSpeakerEmbeddingMs / 1000f) {
            return if (finMs - lastSpeakerTsMs <= 2500L) lastSpeaker else SpeakerMatch("sin_huella", 0f, 0)
        }
        val emb = try { speakerEngine.computeEmbedding(muestras, cfg.sampleRate) } catch (_: Throwable) { null }
        val match = speakerEngine.identify(emb)
        lastSpeaker = match
        lastSpeakerTsMs = finMs
        return match
    }

    private fun dividirPorHablante(samples: FloatArray, cfg: PipelineConfig): List<PiezaAudio> {
        val sr = cfg.sampleRate
        val unica = listOf(PiezaAudio(0, samples))
        if (samples.size < (sr * 2.8f).toInt()) return unica
        val ventana = sr * cfg.speakerSplitWindowMs / 1000
        if (ventana <= 0 || samples.size <= ventana * 2) return unica
        val paso = maxOf(ventana / 2, samples.size / 24)
        val minPieza = (sr * 1.2f).toInt()
        val cortes = ArrayList<Int>()
        var embPrev: FloatArray? = null
        var ultimoCorte = 0
        var offset = 0
        while (offset + ventana <= samples.size && cortes.size < 3 && isRunning.get()) {
            val emb = try { speakerEngine.computeEmbedding(samples.copyOfRange(offset, offset + ventana), sr) } catch (_: Throwable) { null }
            if (emb != null) {
                val prev = embPrev
                if (prev != null && similitudCoseno(prev, emb) < cfg.speakerChangeThreshold) {
                    val corte = refinarCorte(samples, offset - paso / 2 + ventana / 2, sr)
                    if (corte - ultimoCorte >= minPieza && samples.size - corte >= minPieza) { cortes.add(corte); ultimoCorte = corte }
                }
                embPrev = emb
            }
            offset += paso
        }
        if (cortes.isEmpty()) return unica
        val piezas = ArrayList<PiezaAudio>()
        var ini = 0
        for (c in cortes) { piezas.add(PiezaAudio(ini, samples.copyOfRange(ini, c))); ini = c }
        piezas.add(PiezaAudio(ini, samples.copyOfRange(ini, samples.size)))
        return piezas
    }

    private fun refinarCorte(samples: FloatArray, centro: Int, sr: Int): Int {
        val radio = (sr * 0.35f).toInt()
        val bloque = maxOf(1, sr / 100)
        val desde = maxOf(0, centro - radio)
        val hasta = minOf(samples.size - bloque, centro + radio)
        if (hasta <= desde) return centro.coerceIn(0, samples.size)
        var mejor = centro.coerceIn(desde, hasta)
        var mejorE = Float.MAX_VALUE
        var i = desde
        while (i <= hasta) {
            var e = 0f
            for (k in i until i + bloque) e += samples[k] * samples[k]
            if (e < mejorE) { mejorE = e; mejor = i + bloque / 2 }
            i += bloque
        }
        return mejor
    }

    private fun clasificarSonidos(audio: FloatArray, sr: Int, conVoz: Boolean) {
        val bruto = try { envTagEngine.classifyAmbient(audio, sr) } catch (_: Throwable) { return }
        if (conVoz) {
            tagConVoz.incrementAndGet()
            MetricasGlobales.tagConVoz.incrementAndGet()
        }
        // Con voz presente se mantiene deteccion de musica/canto >= 0.45 y solo otros sonidos muy seguros (>= 0.60).
        val filtrados = if (conVoz) {
            bruto.filter { (it.nombre in SherpaTagEngine.MUSICA_CLASES && it.prob >= 0.45f) || it.prob >= 0.60f }
        } else bruto

        // Doble confirmacion en ventanas consecutivas para clases propensas a falsos positivos (p. ej. pasos -> Horse/Clip-clop).
        val vistosRuidosos = HashSet<String>()
        val detectados = ArrayList<SonidoDetectado>()
        for (d in filtrados) {
            if (d.nombre in SherpaTagEngine.RUIDOSOS_CONFIRMACION && d.prob < 0.62f) {
                vistosRuidosos.add(d.nombre)
                if (d.nombre in pendientesRuidosos) detectados.add(d)
            } else {
                detectados.add(d)
            }
        }
        pendientesRuidosos = vistosRuidosos

        if (detectados.isEmpty()) return
        val entorno = traducirEntorno(detectados[0].nombre)
        lastEnvironmentTag = entorno
        lastEnvironmentTsMs = System.currentTimeMillis()
        listener.onEntorno(entorno)
        val cooldown = captureEngine.config.tagCooldownMs
        val ahora = System.currentTimeMillis()
        val nuevos = ArrayList<SonidoDetectado>()
        for (d in detectados) {
            val prev = ultimoSonidoTs[d.nombre] ?: 0L
            if (ahora - prev > cooldown) { ultimoSonidoTs[d.nombre] = ahora; nuevos.add(d) }
        }
        if (nuevos.isEmpty()) return
        val probs = JSONObject()
        for (d in nuevos) probs.put(d.nombre, fin(d.prob))
        val metricas = JSONObject()
        metricas.put("probs", probs)
        metricas.put("ventanas", tagVentanas.get())
        metricas.put("desc_rms", tagDescRms.get())
        metricas.put("desc_cola", tagDescCola.get())
        metricas.put("desc_asr", tagDescAsr.get())
        metricas.put("con_voz", conVoz)
        MetricasGlobales.eventosSonido.incrementAndGet()
        listener.onEvento(EventoColaLocal(
            uuid = UUID.randomUUID().toString(), tipo = "sonido", hablante = "entorno", confianzaHablante = 0f,
            persona = 0, texto = null, sonidos = nuevos.map { it.nombre }, entorno = entorno,
            metricasJson = metricas.toString(), creadoEnIso = isoDesdeMs(ahora)
        ))
    }

    private fun aplicarFiltroPasaAltos(muestras: FloatArray): FloatArray {
        val salida = FloatArray(muestras.size)
        for (i in muestras.indices) {
            val x = muestras[i]
            val y = alphaHighPass * (prevHpOutput + x - prevHpInput)
            prevHpInput = x; prevHpOutput = y
            salida[i] = y.coerceIn(-1f, 1f)
        }
        return salida
    }

    private fun etiquetaRuido(): String = when {
        pisoRuido < 0.003f -> "Bajo"
        pisoRuido < 0.009f -> "Medio"
        else -> "Alto"
    }

    private fun sinAgc(muestras: FloatArray, vadActiva: Boolean): FloatArray {
        val rms = calcularRms(muestras)
        if (!vadActiva) {
            val a = if (rms <= pisoRuido) 0.08f else 0.05f
            pisoRuido = (pisoRuido * (1.0f - a) + rms * a).coerceIn(0.0008f, 0.025f)
        }
        gananciaActual = 1.0f
        listener.onAgc(1.0f, etiquetaRuido())
        return muestras
    }

    private fun actualizarAgcYProcesar(muestras: FloatArray, vadActiva: Boolean, cfg: PipelineConfig): FloatArray {
        val gMax = maxOf(1.0f, cfg.agcMax)
        val rmsBloque = calcularRms(muestras)
        val picoBloque = calcularPico(muestras)
        if (picoBloque * gananciaActual > 0.78f || rmsBloque * gananciaActual > 0.14f) {
            val gPico = if (picoBloque > 0.0001f) 0.72f / picoBloque else gMax
            val gRms = if (rmsBloque > 0.0001f) 0.09f / rmsBloque else gMax
            val objetivoRapido = minOf(gPico, gRms).coerceIn(GANANCIA_MIN, gMax)
            if (objetivoRapido < gananciaActual) gananciaActual = gananciaActual * 0.25f + objetivoRapido * 0.75f
        } else {
            if (!vadActiva) {
                val a = if (rmsBloque <= pisoRuido) 0.08f else 0.05f
                pisoRuido = (pisoRuido * (1.0f - a) + rmsBloque * a).coerceIn(0.0008f, 0.025f)
            }
            val limitePorRuido = (0.024f / pisoRuido).coerceIn(GANANCIA_MIN, gMax)
            if (vadActiva || rmsBloque > pisoRuido * 1.45f) {
                val refRms = maxOf(rmsBloque, pisoRuido * 1.5f)
                val deseada = (cfg.agcObjetivo / refRms).coerceIn(GANANCIA_MIN, gMax)
                val objetivoLento = minOf(deseada, limitePorRuido)
                if (objetivoLento > gananciaActual) {
                    gananciaActual = (gananciaActual + (objetivoLento - gananciaActual) * 0.06f).coerceIn(GANANCIA_MIN, gMax)
                } else if (objetivoLento < gananciaActual) {
                    gananciaActual = (gananciaActual + (objetivoLento - gananciaActual) * 0.15f).coerceIn(GANANCIA_MIN, gMax)
                }
            } else {
                val standby = minOf(4.5f, limitePorRuido)
                gananciaActual = (gananciaActual + (standby - gananciaActual) * 0.04f).coerceIn(GANANCIA_MIN, gMax)
            }
        }
        listener.onAgc(gananciaActual, etiquetaRuido())
        val salida = FloatArray(muestras.size)
        val g = gananciaActual
        for (i in muestras.indices) {
            val amp = muestras[i] * g
            val absAmp = abs(amp)
            salida[i] = if (absAmp <= 0.85f) amp else {
                val exceso = absAmp - 0.85f
                val c = 0.85f + 0.14f * (exceso / (1.0f + exceso))
                if (amp >= 0f) c else -c
            }
        }
        return salida
    }

    private fun esTranscripcionValida(texto: String): Boolean {
        val limpio = texto.trim()
        if (limpio.length < 2) return false
        if (limpio.count { it.isLetter() } < 2) return false
        val soloLetras = limpio.lowercase(Locale.ROOT).filter { it.isLetter() }
        return soloLetras !in MULETILLAS
    }

    private fun extraerMetricas(muestras: FloatArray, texto: String, durSec: Float): AcousticMetrics {
        val rms = calcularRms(muestras)
        val rmsDb = (20.0 * log10(maxOf(rms.toDouble(), 0.00003))).toFloat()
        return AcousticMetrics(rmsDb, calcularPico(muestras), if (durSec > 0f) texto.length / durSec else 0f, durSec)
    }

    private fun guardarDiagnostico(muestras: FloatArray, cfg: PipelineConfig, usaAgc: Boolean, durSec: Float, decodeMs: Long,
                                   rtf: Float, match: SpeakerMatch, texto: String, eventoUuid: String) {
        try {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            val dir = File(base, "diagnostico_audio")
            if (!dir.exists()) dir.mkdirs()
            val agcTag = if (usaAgc) "agc1" else "agc0"
            val wav = File(dir, "seg_${System.currentTimeMillis()}_$agcTag.wav")
            escribirWav16(wav, muestras, cfg.sampleRate)
            val csv = File(dir, "metricas_diagnostico.csv")
            val cabecera = !csv.exists()
            synchronized(LabStorageLock) {
                FileOutputStream(csv, true).bufferedWriter(Charsets.UTF_8).use { w ->
                    if (cabecera) {
                        w.write("archivo,agc,duracion_s,decode_ms,rtf,perdida_captura_pct,cola_descartada_pct,hablante,persona,transcripcion,evento_uuid")
                        w.newLine()
                    }
                    val limpio = texto.replace("\"", "'").replace("\n", " ")
                    w.write(String.format(Locale.US, "%s,%b,%.2f,%d,%.3f,%.2f,%.2f,%s,%d,\"%s\",%s",
                        wav.name, usaAgc, durSec, decodeMs, rtf,
                        captureEngine.getCaptureLossPercentage(), captureEngine.getDroppedAudioPercentage(),
                        match.hablante, match.persona, limpio, eventoUuid))
                    w.newLine()
                }
                val wavs = dir.listFiles { f -> f.name.endsWith(".wav") }
                if (wavs != null && wavs.size > 300) {
                    wavs.sortBy { it.lastModified() }
                    for (k in 0 until wavs.size - 300) wavs[k].delete()
                }
            }
        } catch (_: Throwable) {}
    }

    private fun escribirWav16(file: File, muestras: FloatArray, sampleRate: Int) {
        val dataSize = muestras.size * 2
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray(Charsets.US_ASCII)); h.putInt(36 + dataSize)
        h.put("WAVE".toByteArray(Charsets.US_ASCII)); h.put("fmt ".toByteArray(Charsets.US_ASCII))
        h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(sampleRate); h.putInt(sampleRate * 2)
        h.putShort(2); h.putShort(16); h.put("data".toByteArray(Charsets.US_ASCII)); h.putInt(dataSize)
        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (v in muestras) pcm.putShort((v * 32767f).toInt().coerceIn(-32768, 32767).toShort())
        FileOutputStream(file).use { out -> out.write(h.array()); out.write(pcm.array()) }
    }

    private fun unir(frames: List<FloatArray>, cantidad: Int): FloatArray {
        var total = 0
        for (i in 0 until cantidad) total += frames[i].size
        val out = FloatArray(total)
        var pos = 0
        for (i in 0 until cantidad) { frames[i].copyInto(out, pos); pos += frames[i].size }
        return out
    }

    private fun calcularRms(m: FloatArray): Float {
        if (m.isEmpty()) return 0f
        var s = 0.0
        for (v in m) s += v * v
        return sqrt(s / m.size).toFloat()
    }

    private fun calcularPico(m: FloatArray): Float {
        var p = 0f
        for (v in m) { val a = abs(v); if (a > p) p = a }
        return p
    }

    private fun fin(x: Float): Double = if (x.isNaN() || x.isInfinite()) 0.0 else x.toDouble()

    private fun isoDesdeMs(ms: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(ms))
    }

    private fun horaCorta(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    companion object {
        private const val GANANCIA_MIN = 1.0f
        private val MULETILLAS = setOf("m", "mm", "mmm", "eh", "ehh", "oh", "ah", "uh", "um", "hm", "hmm", "mhm", "aha")
    }
}
