package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

class RefuerzoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val ctx = applicationContext
        SonidoAmbiente.ctx = ctx
        Thread {
            while (true) {
                try { Thread.sleep(120_000L) } catch (_: InterruptedException) {}
                try { LaboratorioSync.subirPendientes(ctx, false); SonidoAmbiente.subir(ctx) } catch (_: Throwable) {}
                try { Refuerzo.pasada(ctx) } catch (e: Throwable) { Refuerzo.estado = "Error: ${e.message}" }
            }
        }.apply { isDaemon = true }.start()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                if (a is AgenteActivity) Vivo.ponerBoton(a)
                if (a is MainActivity) Refuerzo.ponerBoton(a)
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}

/** Apoyo online para la escucha continua: sube solo lo difícil y los sonidos sin voz. */
object Refuerzo {
    @Volatile var estado = "Sin actividad"
    private fun prefs(c: Context) = c.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)
    fun activo(c: Context) = prefs(c).getBoolean("refuerzo", false)
    private fun soloWifi(c: Context) = prefs(c).getBoolean("refuerzo_wifi", true)
    private fun tope(c: Context) = prefs(c).getInt("refuerzo_tope", 300)
    private fun hoy() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    private fun usados(c: Context) = if (prefs(c).getString("ref_dia", "") == hoy()) prefs(c).getInt("ref_n", 0) else 0
    private fun dir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "diagnostico_audio")
    private fun ambiente(c: Context) = File(c.filesDir, "ambiente_ref").apply { mkdirs() }

    private fun asegurarDiagnostico(c: Context) {
        if (!prefs(c).getBoolean("diagnostico", false)) prefs(c).edit().putBoolean("diagnostico", true).putBoolean("ref_puso_diag", true).apply()
    }

    private fun poner(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("refuerzo", on).apply()
        if (on) asegurarDiagnostico(c)
        else if (prefs(c).getBoolean("ref_puso_diag", false) && !LaboratorioSync.activo(c))
            prefs(c).edit().putBoolean("diagnostico", false).putBoolean("ref_puso_diag", false).apply()
    }

    private fun enviar(c: Context, f: File, hablante: String, dur: String, texto: String, decode: String, rtf: String): Boolean {
        val base = (prefs(c).getString("supabase_url", "") ?: "").trim().trimEnd('/')
        val clave = (prefs(c).getString("clave", "") ?: "").trim()
        if (base.isEmpty() || clave.isEmpty()) { estado = "Falta URL o Clave"; return false }
        return try {
            val con = URL("$base/functions/v1/lab-subir").openConnection() as HttpURLConnection
            con.requestMethod = "POST"; con.connectTimeout = 20000; con.readTimeout = 60000; con.doOutput = true
            con.setRequestProperty("Content-Type", "audio/wav")
            con.setRequestProperty("x-mi-token", clave)
            con.setRequestProperty("x-archivo", f.name)
            con.setRequestProperty("x-hablante", hablante)
            con.setRequestProperty("x-dur", dur)
            con.setRequestProperty("x-decode", decode)
            con.setRequestProperty("x-rtf", rtf)
            con.setRequestProperty("x-texto", URLEncoder.encode(texto.take(1200), "UTF-8"))
            con.outputStream.use { it.write(f.readBytes()) }
            val ok = con.responseCode in 200..299
            if (ok) prefs(c).edit().putString("ref_dia", hoy()).putInt("ref_n", usados(c) + 1).apply()
            estado = if (ok) "Subiendo bien" else "Error HTTP ${con.responseCode}"
            ok
        } catch (e: Exception) { estado = "Error: ${e.message}"; false }
    }

    fun pasada(c: Context) {
        if (!activo(c)) return
        asegurarDiagnostico(c)
        val viejo = System.currentTimeMillis() - 48 * 3600_000L
        ambiente(c).listFiles()?.filter { it.lastModified() < viejo }?.forEach { it.delete() }
        val propio = prefs(c).getBoolean("ref_puso_diag", false) && !LaboratorioSync.activo(c)
        if (propio) dir(c).listFiles { f -> f.name.endsWith(".wav") && f.lastModified() < System.currentTimeMillis() - 6 * 3600_000L }?.forEach { it.delete() }
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.getNetworkCapabilities(cm.activeNetwork ?: return) ?: return
        if (soloWifi(c) && !red.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { estado = "Esperando Wi-Fi"; return }
        var n = 0
        val registro = File(c.filesDir, "lab_subidos.txt")
        val hechos = if (registro.exists()) registro.readLines().toHashSet() else hashSetOf<String>()
        val csv = File(dir(c), "metricas_diagnostico.csv")
        if (csv.exists()) for (linea in csv.readLines().drop(1).asReversed()) {
            if (n >= 8 || usados(c) >= tope(c)) break
            val p = linea.split(",", limit = 10)
            if (p.size < 10 || p[0] in hechos) continue
            val d = p[2].toFloatOrNull() ?: continue
            val t = p[9].trim().trim('"')
            if (d < 1f || !(t.isBlank() || d > 12f || (d > 2f && t.length / d < 4f))) continue
            val f = File(dir(c), p[0])
            if (!f.exists()) continue
            if (!enviar(c, f, p[7], p[2], t, p[3], p[4])) return
            registro.appendText(p[0] + "\n"); n++
            if (propio) f.delete()
        }
        for (f in (ambiente(c).listFiles() ?: return).sortedByDescending { it.name }.take(4)) {
            if (usados(c) >= tope(c) || !enviar(c, f, "ambiente", "10", "", "0", "0")) return
            f.delete()
        }
    }

    fun ponerBoton(a: Activity) {
        val previo = a.window.decorView.findViewWithTag<View>("refuerzo") as Button?
        val b = previo ?: Button(a).apply {
            tag = "refuerzo"; textSize = 10f; setTextColor(Color.WHITE)
            setOnClickListener { menu(a) }
            a.addContentView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        b.text = if (activo(a)) "REFUERZO: SÍ" else "REFUERZO: NO"
        b.setBackgroundColor(Color.parseColor(if (activo(a)) "#059669" else "#475569"))
    }

    private fun menu(a: Activity) {
        val pendientes = ambiente(a).listFiles()?.size ?: 0
        val opciones = arrayOf(
            if (activo(a)) "Apagar refuerzo" else "Activar refuerzo (incluye voces de otros)",
            if (soloWifi(a)) "Solo Wi-Fi: SÍ" else "Solo Wi-Fi: NO",
            "Tope diario: ${tope(a)} clips")
        AlertDialog.Builder(a).setTitle("Hoy: ${usados(a)} subidos, $pendientes sonidos en cola. $estado")
            .setItems(opciones) { _, i ->
                when (i) {
                    0 -> {
                        poner(a, !activo(a))
                        android.widget.Toast.makeText(a, "Detén e inicia la escucha para aplicar el cambio", android.widget.Toast.LENGTH_LONG).show()
                    }
                    1 -> prefs(a).edit().putBoolean("refuerzo_wifi", !soloWifi(a)).apply()
                    else -> prefs(a).edit().putInt("refuerzo_tope", when (tope(a)) { 100 -> 300; 300 -> 600; else -> 100 }).apply()
                }
                ponerBoton(a)
            }.show()
    }

    private val buf = ShortArray(160000)
    private var n = 0
    private var piso = 1000.0
    private var ultimo = 0L

    /** Con el Laboratorio activado ya muestrea SonidoAmbiente, así que aquí no se duplica. */
    fun recibir(frame: ShortArray) {
        val c = SonidoAmbiente.ctx ?: return
        if (!activo(c) || LaboratorioSync.activo(c) || OidoForegroundService.captandoVozActiva) { n = 0; return }
        val k = minOf(frame.size, buf.size - n)
        System.arraycopy(frame, 0, buf, n, k)
        n += k
        if (n < buf.size) return
        n = 0
        var acc = 0.0
        for (s in buf) acc += s.toDouble() * s
        val rms = sqrt(acc / buf.size)
        piso = minOf(rms, piso * 1.05 + 1.0)
        val ahora = System.currentTimeMillis()
        val llamativo = rms > maxOf(150.0, piso * 1.8)
        if (ahora - ultimo < 60_000L || (!llamativo && ahora - ultimo < 600_000L)) return
        ultimo = ahora
        val copia = buf.clone()
        Thread {
            try {
                val datos = copia.size * 2
                val b = ByteBuffer.allocate(44 + datos).order(ByteOrder.LITTLE_ENDIAN)
                b.put("RIFF".toByteArray()).putInt(36 + datos).put("WAVEfmt ".toByteArray()).putInt(16)
                b.putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                b.put("data".toByteArray()).putInt(datos)
                for (s in copia) b.putShort(s)
                File(ambiente(c), "ref_$ahora.wav").writeBytes(b.array())
                val todos = ambiente(c).listFiles()?.sortedBy { it.name } ?: return@Thread
                todos.take((todos.size - 40).coerceAtLeast(0)).forEach { it.delete() }
            } catch (_: Throwable) {}
        }.start()
    }
}
