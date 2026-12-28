package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Lock compartido entre SpeechPipelineProcessor, LaboratorioSync y Refuerzo para evitar carreras en diagnostico_audio/ y lab_subidos.txt. */
object LabStorageLock

/**
 * Toma los turnos que el modo diagnóstico ya guarda (WAV + CSV) y sube una muestra al servidor,
 * donde modelos online los transcriben para compararlos con el modelo local.
 */
object LaboratorioSync {
    @Volatile var estado = "Sin actividad"
    private val ocupado = AtomicBoolean(false)

    private class Fila(val nombre: String, val dur: Float, val texto: String, val hablante: String, val decodeMs: Int, val rtf: Float, val eventoUuid: String)

    private fun prefs(c: Context) = c.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)
    fun activo(c: Context): Boolean = prefs(c).getBoolean("lab_activo", false)
    fun soloWifi(c: Context): Boolean = prefs(c).getBoolean("lab_wifi", true)
    private fun carpeta(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "diagnostico_audio")
    private fun registro(c: Context) = File(c.filesDir, "lab_subidos.txt")

    /** Enciende o apaga el laboratorio. Al apagarlo se deja de guardar y subir audio; el diagnóstico se apaga solo si lo encendió el laboratorio. */
    fun poner(c: Context, encendido: Boolean) {
        val p = prefs(c)
        val e = p.edit().putBoolean("lab_activo", encendido)
        if (encendido) {
            if (!p.getBoolean("diagnostico", false)) { e.putBoolean("diagnostico", true); e.putBoolean("lab_activo_diag", true) }
        } else if (p.getBoolean("lab_activo_diag", false)) {
            e.putBoolean("diagnostico", false); e.putBoolean("lab_activo_diag", false)
        }
        e.apply()
        estado = if (encendido) "Muestreo activado" else "Muestreo apagado"
    }

    private fun subidos(c: Context): MutableSet<String> {
        return synchronized(LabStorageLock) {
            val f = registro(c)
            if (f.exists()) f.readLines().toMutableSet() else mutableSetOf()
        }
    }

    private fun caps(c: Context): NetworkCapabilities? {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.activeNetwork ?: return null
        return cm.getNetworkCapabilities(red)
    }
    private fun hayInternet(c: Context) = caps(c)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    private fun enWifi(c: Context): Boolean {
        val k = caps(c) ?: return false
        return k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    // 1 de cada 4 turnos, más los sospechosos: sin texto, muy largos o con muy poco texto para su duración.
    private fun elegible(nombre: String, dur: Float, texto: String): Boolean {
        if (dur < 1.0f) return false
        if (texto.isBlank()) return true
        val densidad = texto.length / dur
        return abs(nombre.hashCode()) % 4 == 0 || dur > 12f || (dur > 2f && densidad < 4f)
    }

    fun parseCsvLine(linea: String): List<String> {
        val out = ArrayList<String>(11)
        val sb = StringBuilder()
        var enComillas = false
        var i = 0
        while (i < linea.length) {
            val ch = linea[i]
            if (ch == '"') {
                if (enComillas && i + 1 < linea.length && linea[i + 1] == '"') {
                    sb.append('"'); i++
                } else {
                    enComillas = !enComillas
                }
            } else if (ch == ',' && !enComillas) {
                out.add(sb.toString()); sb.setLength(0)
            } else {
                sb.append(ch)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    private fun leerFilas(c: Context): List<Fila> {
        val csv = File(carpeta(c), "metricas_diagnostico.csv")
        if (!csv.exists()) return emptyList()
        val salida = ArrayList<Fila>()
        val lineas = synchronized(LabStorageLock) { if (csv.exists()) csv.readLines() else emptyList() }
        for (linea in lineas.drop(1)) {
            val p = parseCsvLine(linea)
            if (p.size < 10) continue
            val dur = p[2].toFloatOrNull() ?: continue
            val texto = p[9].trim()
            val uuid = if (p.size >= 11) p[10].trim() else ""
            salida.add(Fila(p[0], dur, texto, p[7], p[3].toIntOrNull() ?: 0, p[4].toFloatOrNull() ?: 0f, uuid))
        }
        return salida
    }

    fun resumen(c: Context): String {
        val dir = carpeta(c)
        val wavs = synchronized(LabStorageLock) { dir.listFiles { f -> f.name.endsWith(".wav") }?.size ?: 0 }
        val hechos = subidos(c)
        val pend = leerFilas(c).count { it.nombre !in hechos && File(dir, it.nombre).exists() && elegible(it.nombre, it.dur, it.texto) }
        return "Audios guardados en el teléfono: $wavs\nSubidos al laboratorio: ${hechos.size}\nPendientes de subir: $pend\nRefuerzo hoy: ${Refuerzo.usados(c)}\nEstado: $estado"
    }

    /** Sube un WAV en binario (sin base64) con hasta 3 intentos. Devuelve "" si salió bien o el motivo exacto del fallo. */
    private fun enviarWav(c: Context, url: String, f: Fila, wav: ByteArray): String {
        var ultimo = ""
        for (intento in 1..3) {
            var con: HttpURLConnection? = null
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                con = conn
                conn.requestMethod = "POST"; conn.connectTimeout = 20000; conn.readTimeout = 60000; conn.doOutput = true
                conn.setFixedLengthStreamingMode(wav.size)
                conn.setRequestProperty("Content-Type", "audio/wav")
                conn.setRequestProperty("Connection", "close")
                if (!SupabaseAuth.aplicarAuth(c, conn, "x-mi-token", "clave")) return "Falta sesión o Clave"
                conn.setRequestProperty("x-archivo", f.nombre)
                conn.setRequestProperty("x-hablante", f.hablante)
                conn.setRequestProperty("x-dur", f.dur.toString())
                conn.setRequestProperty("x-decode", f.decodeMs.toString())
                conn.setRequestProperty("x-rtf", f.rtf.toString())
                conn.setRequestProperty("x-texto", URLEncoder.encode(f.texto.take(1200), "UTF-8"))
                if (f.eventoUuid.isNotEmpty()) conn.setRequestProperty("x-evento-id", f.eventoUuid)
                conn.outputStream.use { it.write(wav) }
                val codigo = conn.responseCode
                (if (codigo in 200..299) conn.inputStream else conn.errorStream)?.close()
                if (codigo in 200..299) return ""
                ultimo = "HTTP $codigo"
                if (codigo in 400..499) return ultimo
            } catch (e: Exception) {
                ultimo = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                try { con?.disconnect() } catch (_: Exception) {}
            }
            try { Thread.sleep(1500L * intento) } catch (_: InterruptedException) {}
        }
        return ultimo
    }

    fun subirPendientes(c: Context, forzar: Boolean): String {
        if (!forzar && !activo(c)) return "Muestreo desactivado"
        if (!ocupado.compareAndSet(false, true)) return "Ya hay una subida en curso"
        try {
            val base = SupabaseAuth.urlBase(c)
            if (base.isEmpty() || !SupabaseAuth.tieneCredencialPara(c, "clave")) { estado = "Falta iniciar sesión o Clave"; return estado }
            if (!hayInternet(c)) { estado = "Sin internet"; return estado }
            if (soloWifi(c) && !enWifi(c)) { estado = "Esperando Wi-Fi (activo solo Wi-Fi)"; return estado }
            val dir = carpeta(c)
            val hechos = subidos(c)
            var enviados = 0
            var fallo = ""
            for (f in leerFilas(c).asReversed()) {
                if (enviados >= 8 || fallo.isNotEmpty()) break
                if (!forzar && !activo(c)) break
                if (f.nombre in hechos || !elegible(f.nombre, f.dur, f.texto)) continue
                val wav = File(dir, f.nombre)
                if (!wav.exists()) continue
                val r = enviarWav(c, "$base/functions/v1/lab-subir", f, wav.readBytes())
                if (r.isEmpty()) {
                    synchronized(LabStorageLock) { registro(c).appendText(f.nombre + "\n") }
                    hechos.add(f.nombre)
                    enviados++
                } else fallo = r
            }
            estado = if (fallo.isNotEmpty()) "Error al subir: $fallo" else "Subidos $enviados en la última pasada"
            return estado
        } catch (e: Exception) {
            estado = "Error: ${e.message}"
            return estado
        } finally {
            ocupado.set(false)
        }
    }
}

class LaboratorioActivity : Activity() {
    private lateinit var estadoTxt: TextView
    private lateinit var informeTxt: TextView
    private lateinit var btnMuestreo: Button
    private lateinit var btnWifi: Button
    private val prefsRef by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val refresco = object : Runnable {
        override fun run() { actualizarEstado(); handler.postDelayed(this, 4000L) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun fondo(color: String, r: Float, borde: String? = null) = GradientDrawable().apply {
        setColor(Color.parseColor(color)); cornerRadius = r * resources.displayMetrics.density
        if (borde != null) setStroke(dp(1), Color.parseColor(borde))
    }
    private fun boton(t: String, c: String, margenDer: Boolean, a: () -> Unit) = Button(this).apply {
        text = t; textSize = 12f; setTextColor(Color.WHITE); background = fondo(c, 8f)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (margenDer) rightMargin = dp(6) }
        setOnClickListener { a() }
    }

    private fun etiquetas() {
        val on = LaboratorioSync.activo(this)
        btnMuestreo.text = if (on) "Muestreo: ACTIVADO (toca para apagar)" else "Muestreo: APAGADO (toca para activar)"
        btnMuestreo.background = fondo(if (on) "#059669" else "#7C3AED", 8f)
        btnWifi.text = if (LaboratorioSync.soloWifi(this)) "Solo Wi-Fi: SÍ" else "Solo Wi-Fi: NO"
    }

    private fun actualizarEstado() {
        Thread {
            val t = LaboratorioSync.resumen(this)
            runOnUiThread { estadoTxt.text = t }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiTema.BG))
            setPadding(dp(14), dp(18), dp(14), dp(12))
            fitsSystemWindows = true
        }
        raiz.addView(TextView(this).apply { text = "Laboratorio"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC")) })
        raiz.addView(TextView(this).apply { text = "Tu modelo local frente a modelos online"; textSize = 12f; setTextColor(Color.parseColor("#22D3EE")); setPadding(0, 0, 0, dp(8)) })
        raiz.addView(TextView(this).apply {
            text = "Con el muestreo activo, parte del audio de tus turnos (1 de cada 4 y los dudosos) se sube con Wi-Fi para transcribirlo en la nube y comparar. El audio se borra del servidor al terminar la comparación. Incluye voces de otras personas: avísales o apágalo."
            textSize = 11.5f; setTextColor(Color.parseColor("#94A3B8"))
            background = fondo("#111827", 10f, "#1F2937"); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        val fila1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnMuestreo = boton("", "#7C3AED", true) {
            val nuevo = !LaboratorioSync.activo(this)
            LaboratorioSync.poner(this, nuevo)
            etiquetas()
            estadoTxt.text = if (nuevo) "Muestreo activado. Reinicia la escucha (Detener e Iniciar) para que empiece a guardar el audio de cada turno."
            else "Muestreo apagado: ya no se sube audio. Reinicia la escucha para dejar de guardar el audio local."
        }
        btnWifi = boton("", "#0F766E", false) {
            prefsRef.edit().putBoolean("lab_wifi", !LaboratorioSync.soloWifi(this)).apply()
            etiquetas()
        }
        fila1.addView(btnMuestreo); fila1.addView(btnWifi)
        raiz.addView(fila1)

        estadoTxt = TextView(this).apply {
            textSize = 12.5f; setTextColor(Color.parseColor("#CBD5E1")); typeface = Typeface.MONOSPACE
            background = fondo("#111827", 10f, "#1F2937"); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(8) }
        }
        raiz.addView(estadoTxt)

        val fila2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fila2.addView(boton("Subir ahora", "#2563EB", true) {
            estadoTxt.text = "Subiendo…"
            Thread {
                LaboratorioSync.subirPendientes(this, true)
                runOnUiThread { actualizarEstado() }
            }.start()
        })
        fila2.addView(boton("Ver informe", "#0891B2", false) { verInforme() })
        raiz.addView(fila2)

        val scroll = ScrollView(this).apply {
            background = fondo("#111827", 12f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) }
        }
        informeTxt = TextView(this).apply {
            text = "Pulsa «Ver informe» para ver los resultados."
            textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#CBD5E1")); setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        scroll.addView(informeTxt)
        raiz.addView(scroll)
        raiz.addView(Button(this).apply {
            text = "Volver"; textSize = 12f; setTextColor(Color.WHITE); background = fondo("#475569", 8f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener { finish() }
        })
        setContentView(raiz)
        etiquetas()
    }

    private fun verInforme() {
        val base = SupabaseAuth.urlBase(this)
        if (base.isEmpty() || !SupabaseAuth.tieneCredencialPara(this, "cerebro_token")) {
            informeTxt.text = "Inicia sesión en la pantalla principal o guarda el token del agente."
            return
        }
        informeTxt.text = "Cargando informe…"
        Thread {
            var conn: HttpURLConnection? = null
            val texto = try {
                val c = URL("$base/functions/v1/lab-informe").openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 15000; c.readTimeout = 60000
                if (!SupabaseAuth.aplicarAuth(this, c, "x-token", "cerebro_token")) {
                    return@Thread runOnUiThread { informeTxt.text = "Falta sesión o token del agente." }
                }
                val codigo = c.responseCode
                val cuerpo = (if (codigo in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (codigo in 200..299) JSONObject(cuerpo).optString("texto", "(vacío)") else "Error HTTP $codigo: $cuerpo"
            } catch (e: Exception) { "No pude cargar el informe: ${e.message}" }
            finally { try { conn?.disconnect() } catch (_: Exception) {} }
            runOnUiThread { informeTxt.text = texto }
        }.start()
    }

    override fun onResume() { super.onResume(); handler.post(refresco) }
    override fun onPause() { handler.removeCallbacks(refresco); super.onPause() }
}
