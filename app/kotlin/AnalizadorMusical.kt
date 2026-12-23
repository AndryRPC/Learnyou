package com.k2fsa.sherpa.onnx

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Mediciones acusticas y musicales calculadas localmente sobre PCM crudo (sin AGC).
 * Produce un JSON compatible con las Edge Functions `oidos` y `cerebro`.
 */
data class AnalisisMusical(
    val notaDominante: String,
    val frecuenciaHz: Double,
    val desviacionCents: Int,
    val notasPrincipales: List<String>,
    val acordeDominante: String,
    val progresion: List<String>,
    val bpm: Int,
    val rmsDb: Double,
    val tonalidadEstimada: String,
    val duracionS: Double
) {
    fun aJson(): JSONObject {
        val o = JSONObject()
        if (notaDominante.isNotEmpty()) {
            o.put("nota_dominante", notaDominante)
            o.put("frecuencia_hz", (frecuenciaHz * 10.0).roundToInt() / 10.0)
            o.put("desviacion_cents", desviacionCents)
        }
        if (notasPrincipales.isNotEmpty()) o.put("notas_principales", JSONArray(notasPrincipales))
        if (acordeDominante.isNotEmpty()) o.put("acorde_dominante", acordeDominante)
        if (progresion.isNotEmpty()) o.put("progresion", JSONArray(progresion))
        if (bpm > 0) o.put("bpm", bpm)
        o.put("rms_db", (rmsDb * 10.0).roundToInt() / 10.0)
        if (tonalidadEstimada.isNotEmpty()) o.put("tonalidad_estimada", tonalidadEstimada)
        o.put("duracion_s", (duracionS * 10.0).roundToInt() / 10.0)
        return o
    }

    fun resumenCorto(): String {
        val partes = ArrayList<String>()
        if (notaDominante.isNotEmpty()) {
            val sgn = if (desviacionCents >= 0) "+" else ""
            partes.add("$notaDominante (${String.format(java.util.Locale.US, "%.1f", frecuenciaHz)} Hz, $sgn$desviacionCents c)")
        }
        if (acordeDominante.isNotEmpty()) partes.add("Acorde $acordeDominante")
        if (progresion.size >= 2) partes.add(progresion.take(6).joinToString(" → "))
        if (bpm > 0) partes.add("$bpm BPM")
        if (tonalidadEstimada.isNotEmpty()) partes.add(tonalidadEstimada)
        return partes.joinToString(" · ")
    }
}

object AnalizadorMusical {
    private val NOMBRES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val NOMBRES_ES = arrayOf("Do", "Do#", "Re", "Re#", "Mi", "Fa", "Fa#", "Sol", "Sol#", "La", "La#", "Si")

    // Perfiles Krumhansl-Schmuckler para estimacion de tonalidad
    private val PERFIL_MAYOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val PERFIL_MENOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun analizar(muestras: ShortArray, sampleRate: Int = 16000): AnalisisMusical? {
        if (muestras.size < sampleRate / 2) return null
        val x = FloatArray(muestras.size) { i -> muestras[i] / 32768f }
        return analizarFloat(x, sampleRate)
    }

    fun analizarFloat(x: FloatArray, sampleRate: Int = 16000): AnalisisMusical? {
        if (x.size < sampleRate / 2) return null
        var acc = 0.0
        for (v in x) acc += v.toDouble() * v.toDouble()
        val rms = sqrt(acc / x.size)
        val rmsDb = 20.0 * log10(rms + 1e-9)
        if (rms < 0.005) return null

        val durS = x.size.toDouble() / sampleRate

        // 1) Pitch monofonico via YIN (65 Hz - 1100 Hz)
        val pitchInfo = detectarNotasYin(x, sampleRate)

        // 2) Chroma Goertzel por ventanas de 1 s (hop 0.5 s) -> acordes y tonalidad
        val chordInfo = detectarAcordesYTonalidad(x, sampleRate)

        // 3) Tempo (BPM) via autocorrelacion del flujo de energia de envolvente
        val bpm = if (durS >= 2.8) detectarBpm(x, sampleRate) else 0

        if (pitchInfo.notaDominante.isEmpty() && chordInfo.acordeDominante.isEmpty() && bpm == 0) {
            return null
        }

        return AnalisisMusical(
            notaDominante = pitchInfo.notaDominante,
            frecuenciaHz = pitchInfo.hz,
            desviacionCents = pitchInfo.cents,
            notasPrincipales = pitchInfo.topNotas,
            acordeDominante = chordInfo.acordeDominante,
            progresion = chordInfo.progresion,
            bpm = bpm,
            rmsDb = rmsDb,
            tonalidadEstimada = chordInfo.tonalidad,
            duracionS = durS
        )
    }

    /** Combina los analisis de varias partes de 30 s sin retener todo el audio en RAM. */
    fun combinar(partes: List<AnalisisMusical>): AnalisisMusical? {
        if (partes.isEmpty()) return null
        if (partes.size == 1) return partes[0]

        val notaPeso = HashMap<String, Double>()
        val notaHz = HashMap<String, Double>()
        val notaCents = HashMap<String, Int>()
        val acordePeso = HashMap<String, Double>()
        val prog = ArrayList<String>()
        val bpms = ArrayList<Int>()
        val tonalidades = HashMap<String, Int>()
        var durTotal = 0.0
        var energiaSum = 0.0

        for (p in partes) {
            durTotal += p.duracionS
            energiaSum += p.rmsDb * p.duracionS
            if (p.notaDominante.isNotEmpty()) {
                notaPeso[p.notaDominante] = (notaPeso[p.notaDominante] ?: 0.0) + p.duracionS
                notaHz[p.notaDominante] = p.frecuenciaHz
                notaCents[p.notaDominante] = p.desviacionCents
            }
            for ((i, n) in p.notasPrincipales.withIndex()) {
                notaPeso[n] = (notaPeso[n] ?: 0.0) + (8 - i).coerceAtLeast(1) * 0.25
            }
            if (p.acordeDominante.isNotEmpty()) {
                acordePeso[p.acordeDominante] = (acordePeso[p.acordeDominante] ?: 0.0) + p.duracionS
            }
            for (c in p.progresion) {
                if (prog.isEmpty() || prog.last() != c) prog.add(c)
            }
            if (p.bpm > 0) bpms.add(p.bpm)
            if (p.tonalidadEstimada.isNotEmpty()) {
                tonalidades[p.tonalidadEstimada] = (tonalidades[p.tonalidadEstimada] ?: 0) + 1
            }
        }

        val notasOrd = notaPeso.entries.sortedByDescending { it.value }.map { it.key }
        val domNota = notasOrd.firstOrNull() ?: ""
        val domAcorde = acordePeso.entries.maxByOrNull { it.value }?.key ?: ""
        val bpmMed = if (bpms.isNotEmpty()) {
            val s = bpms.sorted()
            s[s.size / 2]
        } else 0
        val ton = tonalidades.entries.maxByOrNull { it.value }?.key ?: ""

        return AnalisisMusical(
            notaDominante = domNota,
            frecuenciaHz = notaHz[domNota] ?: 0.0,
            desviacionCents = notaCents[domNota] ?: 0,
            notasPrincipales = notasOrd.take(8),
            acordeDominante = domAcorde,
            progresion = prog.take(12),
            bpm = bpmMed,
            rmsDb = if (durTotal > 0.0) energiaSum / durTotal else -90.0,
            tonalidadEstimada = ton,
            duracionS = durTotal
        )
    }

    private class PitchInfo(
        val notaDominante: String,
        val hz: Double,
        val cents: Int,
        val topNotas: List<String>
    )

    private fun detectarNotasYin(x: FloatArray, sr: Int): PitchInfo {
        val frameSize = 2048
        val hop = 1024
        val tauMin = (sr / 1100.0).toInt().coerceAtLeast(2)
        val tauMax = minOf((sr / 65.0).toInt(), frameSize / 2)
        val threshold = 0.15

        val pesoPorNota = HashMap<String, Double>()
        val hzSumPorNota = HashMap<String, Double>()
        val hzPesoPorNota = HashMap<String, Double>()

        val diff = DoubleArray(tauMax + 1)
        val cmnd = DoubleArray(tauMax + 1)

        var start = 0
        while (start + frameSize <= x.size) {
            var e = 0.0
            for (i in 0 until frameSize) {
                val s = x[start + i].toDouble()
                e += s * s
            }
            val frameRms = sqrt(e / frameSize)
            if (frameRms >= 0.01) {
                val half = frameSize / 2
                diff[0] = 0.0
                for (tau in 1..tauMax) {
                    var sum = 0.0
                    for (j in 0 until half) {
                        val d = x[start + j].toDouble() - x[start + j + tau].toDouble()
                        sum += d * d
                    }
                    diff[tau] = sum
                }
                cmnd[0] = 1.0
                var running = 0.0
                for (tau in 1..tauMax) {
                    running += diff[tau]
                    cmnd[tau] = if (running > 1e-12) diff[tau] * tau / running else 1.0
                }
                var bestTau = -1
                var tau = tauMin
                while (tau <= tauMax) {
                    if (cmnd[tau] < threshold) {
                        while (tau + 1 <= tauMax && cmnd[tau + 1] < cmnd[tau]) tau++
                        bestTau = tau
                        break
                    }
                    tau++
                }
                if (bestTau > tauMin && bestTau < tauMax) {
                    val s0 = cmnd[bestTau - 1]
                    val s1 = cmnd[bestTau]
                    val s2 = cmnd[bestTau + 1]
                    val denom = 2.0 * (s0 - 2.0 * s1 + s2)
                    val delta = if (abs(denom) > 1e-9) ((s0 - s2) / denom).coerceIn(-0.5, 0.5) else 0.0
                    val f0 = sr.toDouble() / (bestTau + delta)
                    if (f0 in 65.0..1100.0) {
                        val midi = 69.0 + 12.0 * (ln(f0 / 440.0) / ln(2.0))
                        val midiInt = midi.roundToInt()
                        val pc = ((midiInt % 12) + 12) % 12
                        val oct = (midiInt / 12) - 1
                        val nombre = "${NOMBRES[pc]}$oct"
                        val w = frameRms
                        pesoPorNota[nombre] = (pesoPorNota[nombre] ?: 0.0) + w
                        hzSumPorNota[nombre] = (hzSumPorNota[nombre] ?: 0.0) + f0 * w
                        hzPesoPorNota[nombre] = (hzPesoPorNota[nombre] ?: 0.0) + w
                    }
                }
            }
            start += hop
        }

        if (pesoPorNota.isEmpty()) return PitchInfo("", 0.0, 0, emptyList())
        val orden = pesoPorNota.entries.sortedByDescending { it.value }.map { it.key }
        val dom = orden.first()
        val hzDom = (hzSumPorNota[dom] ?: 0.0) / (hzPesoPorNota[dom] ?: 1.0)
        val midiDom = 69.0 + 12.0 * (ln(hzDom / 440.0) / ln(2.0))
        val cents = ((midiDom - midiDom.roundToInt()) * 100.0).roundToInt()
        return PitchInfo(dom, hzDom, cents, orden.take(8))
    }

    private class ChordInfo(val acordeDominante: String, val progresion: List<String>, val tonalidad: String)

    private fun detectarAcordesYTonalidad(x: FloatArray, sr: Int): ChordInfo {
        val winSize = sr // 1.0 s
        val hop = sr / 2 // 0.5 s
        if (x.size < winSize) return ChordInfo("", emptyList(), "")

        val globalChroma = DoubleArray(12)
        val acordesVentana = ArrayList<String>()
        val conteoAcordes = HashMap<String, Int>()
        val templates = construirPlantillasAcordes()

        var pos = 0
        while (pos + winSize <= x.size) {
            val chroma = calcularChromaGoertzel(x, pos, winSize, sr)
            var sum = 0.0
            for (v in chroma) sum += v
            if (sum > 1e-6) {
                for (i in 0 until 12) globalChroma[i] += chroma[i]
                var mejorAcorde = ""
                var mejorSim = 0.0
                for ((nombre, tmpl) in templates) {
                    val sim = coseno(chroma, tmpl)
                    if (sim > mejorSim) { mejorSim = sim; mejorAcorde = nombre }
                }
                // Evitar clasificar una nota aislada o ruido plano como acorde
                val activos = chroma.count { it > (sum / 12.0) * 1.4 }
                if (mejorSim >= 0.62 && activos >= 2) {
                    acordesVentana.add(mejorAcorde)
                    conteoAcordes[mejorAcorde] = (conteoAcordes[mejorAcorde] ?: 0) + 1
                }
            }
            pos += hop
        }

        val progresion = ArrayList<String>()
        for (a in acordesVentana) {
            if (progresion.isEmpty() || progresion.last() != a) progresion.add(a)
        }
        val dom = conteoAcordes.entries.maxByOrNull { it.value }?.key ?: ""

        var tonalidad = ""
        val gSum = globalChroma.sum()
        if (gSum > 1e-5 && globalChroma.count { it > (gSum / 12.0) * 0.8 } >= 3) {
            var mejorCorr = 0.60
            for (root in 0 until 12) {
                val maj = correlacionCircular(globalChroma, PERFIL_MAYOR, root)
                if (maj > mejorCorr) { mejorCorr = maj; tonalidad = "${NOMBRES_ES[root]} mayor" }
                val min = correlacionCircular(globalChroma, PERFIL_MENOR, root)
                if (min > mejorCorr) { mejorCorr = min; tonalidad = "${NOMBRES_ES[root]} menor" }
            }
        }
        return ChordInfo(dom, progresion.take(12), tonalidad)
    }

    private fun calcularChromaGoertzel(x: FloatArray, offset: Int, len: Int, sr: Int): DoubleArray {
        val chroma = DoubleArray(12)
        // Usar 4096 muestras centradas (256 ms) para balancear velocidad y resolucion en graves
        val n = minOf(len, 4096)
        val start = offset + (len - n) / 2
        val win = FloatArray(n) { i ->
            val hann = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
            (x[start + i] * hann).toFloat()
        }
        for (oct in 2..5) {
            for (pc in 0 until 12) {
                val midi = (oct + 1) * 12 + pc
                val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
                if (freq >= sr * 0.45) continue
                val mag = goertzelMag(win, freq, sr)
                chroma[pc] += mag * mag
            }
        }
        var norm = 0.0
        for (v in chroma) norm += v * v
        val d = sqrt(norm)
        if (d > 1e-9) for (i in 0 until 12) chroma[i] /= d
        return chroma
    }

    private fun goertzelMag(samples: FloatArray, freq: Double, sr: Int): Double {
        val omega = 2.0 * PI * freq / sr
        val coeff = 2.0 * cos(omega)
        var s1 = 0.0
        var s2 = 0.0
        for (v in samples) {
            val s0 = v.toDouble() + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return sqrt(maxOf(0.0, power)) / samples.size
    }

    private fun construirPlantillasAcordes(): List<Pair<String, DoubleArray>> {
        val lista = ArrayList<Pair<String, DoubleArray>>(24)
        for (root in 0 until 12) {
            val maj = DoubleArray(12)
            maj[root] = 1.0; maj[(root + 4) % 12] = 0.9; maj[(root + 7) % 12] = 0.95
            val min = DoubleArray(12)
            min[root] = 1.0; min[(root + 3) % 12] = 0.9; min[(root + 7) % 12] = 0.95
            normalizar(maj); normalizar(min)
            lista.add(NOMBRES[root] to maj)
            lista.add("${NOMBRES[root]}m" to min)
        }
        return lista
    }

    private fun detectarBpm(x: FloatArray, sr: Int): Int {
        val hop = (sr * 0.01).toInt().coerceAtLeast(1) // 10 ms (100 fps) para resolucion fina
        val nFrames = x.size / hop
        if (nFrames < 200) return 0
        val energy = DoubleArray(nFrames)
        for (i in 0 until nFrames) {
            var e = 0.0
            val base = i * hop
            for (j in 0 until hop) {
                val s = x[base + j].toDouble()
                e += s * s
            }
            energy[i] = ln(1.0 + 100.0 * sqrt(e / hop))
        }
        val flux = DoubleArray(nFrames)
        var media = 0.0
        for (i in 1 until nFrames) {
            val d = energy[i] - energy[i - 1]
            flux[i] = if (d > 0.0) d else 0.0
            media += flux[i]
        }
        media /= nFrames
        for (i in 0 until nFrames) flux[i] -= media
        var denom = 0.0
        for (v in flux) denom += v * v
        if (denom < 1e-6) return 0

        val fps = sr.toDouble() / hop
        val lagMin = (fps * 60.0 / 180.0).toInt().coerceAtLeast(1)
        val lagMax = minOf((fps * 60.0 / 60.0).toInt(), nFrames / 2)
        var bestLag = 0
        var bestVal = 0.0
        for (lag in lagMin..lagMax) {
            var sum = 0.0
            for (i in 0 until nFrames - lag) sum += flux[i] * flux[i + lag]
            val r = sum / denom
            if (r > bestVal) { bestVal = r; bestLag = lag }
        }
        if (bestLag <= 0 || bestVal < 0.22) return 0
        // Evitar error de octava (medio tempo, p. ej. 70 en lugar de 140 BPM) tolerando +/-1 cuadro por cuantizacion del hop
        val halfCentro = bestLag / 2.0
        var mejorHalfLag = -1
        var mejorHalfVal = 0.0
        for (cand in intArrayOf(halfCentro.toInt(), (halfCentro + 0.5).toInt(), (halfCentro + 1.0).toInt())) {
            if (cand < lagMin || cand > lagMax || cand == bestLag) continue
            var sumH = 0.0
            for (i in 0 until nFrames - cand) sumH += flux[i] * flux[i + cand]
            val rH = sumH / denom
            if (rH > mejorHalfVal) { mejorHalfVal = rH; mejorHalfLag = cand }
        }
        if (mejorHalfLag > 0 && mejorHalfVal >= bestVal * 0.75) {
            return (fps * 60.0 / mejorHalfLag).roundToInt().coerceIn(60, 180)
        }
        return (fps * 60.0 / bestLag).roundToInt().coerceIn(60, 180)
    }

    private fun normalizar(v: DoubleArray) {
        var s = 0.0
        for (x in v) s += x * x
        val d = sqrt(s)
        if (d > 1e-9) for (i in v.indices) v[i] /= d
    }

    private fun coseno(a: DoubleArray, b: DoubleArray): Double {
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        val d = sqrt(na) * sqrt(nb)
        return if (d > 1e-9) dot / d else 0.0
    }

    private fun correlacionCircular(chroma: DoubleArray, perfil: DoubleArray, shift: Int): Double {
        val mA = chroma.average()
        val mB = perfil.average()
        var num = 0.0; var dA = 0.0; var dB = 0.0
        for (i in 0 until 12) {
            val a = chroma[(i + shift) % 12] - mA
            val b = perfil[i] - mB
            num += a * b; dA += a * a; dB += b * b
        }
        val d = sqrt(dA * dB)
        return if (d > 1e-9) num / d else 0.0
    }
}
