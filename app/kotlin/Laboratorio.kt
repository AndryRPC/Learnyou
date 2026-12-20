package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Hilo de fondo que, mientras el proceso vive, sube cada 2 minutos las muestras del laboratorio. */
class LabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val ctx = applicationContext
        Thread {
            while (true) {
                try {
                    Thread.sleep(120_000L)
                    LaboratorioSync.subirPendientes(ctx, false)
                } catch (_: Throwable) {}
            }
        }.apply { isDaemon = true; name = "lab-sync" }.start()
    }
}

/**
 * Toma los turnos que el modo diagnóstico ya guarda (WAV + CSV) y sube una muestra al servidor,
 * donde modelos online los transcriben para compararlos con el modelo local.
 */
object LaboratorioSync {
    @Volatile var estado = "Sin actividad"
    private val ocupado = AtomicBoolean(false)

    private class Fila(val nombre: String, val dur: Float, val texto: String, val hablante: String, val decodeMs: Int, val rtf: Float)

    private fun prefs(c: Context) = c.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)
    fun activo(c: Context): Boolean = prefs(c).getBoolean("lab_activo", false)
    fun soloWifi(c: Context): Boolean = prefs(c).getBoolean("lab_wifi", true)
    private fun carpeta(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "diagnostico_audio")
    private fun registro(c: Context) = File(c.filesDir, "lab_subidos.txt")

    private fun subidos(c: Context): MutableSet<String> {
        val f = registro(c)
        return if (f.exists()) f.readLines().toMutableSet() else mutableSetOf()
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

    private fun leerFilas(c: Context): List<Fila> {
        val csv = File(carpeta(c), "metricas_diagnostico.csv")
        if (!csv.exists()) return emptyList()
        val salida = ArrayList<Fila>()
        for (linea in csv.readLines().drop(1)) {
            val p = linea.split(",", limit = 10)
            if (p.size < 10) continue
            val dur = p[2].toFloatOrNull() ?: continue
            salida.add(Fila(p[0], dur, p[9].trim().trim('"'), p[7], p[3].toIntOrNull() ?: 0, p[4].toFloatOrNull() ?: 0f))
        }
        return salida
    }

    fun resumen(c: Context): String {
        val dir = carpeta(c)
        val wavs = dir.listFiles { f -> f.name.endsWith(".wav") }?.size ?: 0
        val hechos = subidos(c)
        val pend = leerFilas(c).count { it.nombre !in hechos && File(dir, it.nombre).exists() && elegible(it.nombre, it.dur, it.texto) }
        return "Audios guardados en el teléfono: $wavs\nSubidos al laboratorio: ${hechos.size}\nPendientes de subir: $pend\nEstado: $estado"
    }

    private fun enviar(url: String, clave: String, cuerpo: String): Int {
        return try {
            val con = URL(url).openConnection() as HttpURLConnection
            con.requestMethod = "POST"; con.connectTimeout = 15000; con.readTimeout = 60000; con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            con.setRequestProperty("x-mi-token", clave)
            con.outputStream.use { it.write(cuerpo.toByteArray(Charsets.UTF_8)) }
            val codigo = con.responseCode
            (if (codigo in 200..299) con.inputStream else con.errorStream)?.close()
            codigo
        } catch (_: Exception) { -1 }
    }

    fun subirPendientes(c: Context, forzar: Boolean): String {
        if (!forzar && !activo(c)) return "Muestreo desactivado"
        if (!ocupado.compareAndSet(false, true)) return "Ya hay una subida en curso"
        try {
            val p = prefs(c)
            val base = (p.getString("supabase_url", "") ?: "").trim().trimEnd('/')
            val clave = (p.getString("clave", "") ?: "").trim()
            if (base.isEmpty() || clave.isEmpty()) { estado = "Falta URL o Clave"; return estado }
            if (!hayInternet(c)) { estado = "Sin internet"; return estado }
            if (soloWifi(c) && !enWifi(c)) { estado = "Esperando Wi-Fi"; return estado }
            val dir = carpeta(c)
            val hechos = subidos(c)
            var enviados = 0
            var fallo = ""
            for (f in leerFilas(c).asReversed()) {
                if (enviados >= 8 || fallo.isNotEmpty()) break
                if (f.nombre in hechos || !elegible(f.nombre, f.dur, f.texto)) continue
                val wav = File(dir, f.nombre)
                if (!wav.exists()) continue
                val cuerpo = JSONObject()
                    .put("archivo", f.nombre)
                    .put("audio_b64", Base64.encodeToString(wav.readBytes(), Base64.NO_WRAP))
                    .put("hablante", f.hablante).put("dur_s", f.dur.toDouble()).put("texto_local", f.texto)
                    .put("decode_ms", f.decodeMs).put("rtf", f.rtf.toDouble())
                val codigo = enviar("$base/functions/v1/lab-subir", clave, cuerpo.toString())
                if (codigo in 200..299) {
                    registro(c).appendText(f.nombre + "\n")
                    hechos.add(f.nombre)
                    enviados++
                } else fallo = "HTTP $codigo"
            }
            estado = if (fallo.isNotEmpty()) "Error al subir ($fallo)" else "Subidos $enviados en la última pasada"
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
        btnMuestreo.text = if (LaboratorioSync.activo(this)) "Muestreo: ACTIVADO" else "Muestreo: DESACTIVADO"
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
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(14), dp(18), dp(14), dp(12))
        }
        raiz.addView(TextView(this).apply { text = "Laboratorio"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC")) })
        raiz.addView(TextView(this).apply { text = "Tu modelo local frente a modelos online"; textSize = 12f; setTextColor(Color.parseColor("#22D3EE")); setPadding(0, 0, 0, dp(8)) })
        raiz.addView(TextView(this).apply {
            text = "Con el muestreo activo, parte del audio de tus turnos (1 de cada 4 y los dudosos) se sube con Wi-Fi para transcribirlo en la nube y comparar. El audio se borra del servidor al terminar la comparación. Incluye voces de otras personas: avísales o desactívalo."
            textSize = 11.5f; setTextColor(Color.parseColor("#94A3B8"))
            background = fondo("#111827", 10f, "#1F2937"); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        val fila1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnMuestreo = boton("", "#7C3AED", true) {
            val nuevo = !LaboratorioSync.activo(this)
            val e = prefsRef.edit().putBoolean("lab_activo", nuevo)
            if (nuevo) e.putBoolean("diagnostico", true)
            e.apply()
            etiquetas()
            if (nuevo) estadoTxt.text = "Muestreo activado. Reinicia la escucha (Detener e Iniciar) para que empiece a guardar el audio de cada turno."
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
        val base = (prefsRef.getString("supabase_url", "") ?: "").trim().trimEnd('/')
        val token = (prefsRef.getString("cerebro_token", "") ?: "").trim()
        if (base.isEmpty() || token.isEmpty()) {
            informeTxt.text = "Falta la URL de Supabase (pantalla principal) o el token del agente (se guarda en la pantalla Agente)."
            return
        }
        informeTxt.text = "Cargando informe…"
        Thread {
            val texto = try {
                val c = URL("$base/functions/v1/lab-informe").openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 60000; c.setRequestProperty("x-token", token)
                val codigo = c.responseCode
                val cuerpo = (if (codigo in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (codigo in 200..299) JSONObject(cuerpo).optString("texto", "(vacío)") else "Error HTTP $codigo: $cuerpo"
            } catch (e: Exception) { "No pude cargar el informe: ${e.message}" }
            runOnUiThread { informeTxt.text = texto }
        }.start()
    }

    override fun onResume() { super.onResume(); handler.post(refresco) }
    override fun onPause() { handler.removeCallbacks(refresco); super.onPause() }
}
