package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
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
            override fun onActivityResumed(a: Activity) {}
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
    // Tope conservador (50/dia por defecto) para no agotar la cuota gratuita de Groq (100 RPD).
    private fun tope(c: Context) = prefs(c).getInt("refuerzo_tope", 50)
    private fun hoy() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    fun usados(c: Context) = if (prefs(c).getString("ref_dia", "") == hoy()) prefs(c).getInt("ref_n", 0) else 0
    private fun dir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "diagnostico_audio")
    private fun ambiente(c: Context) = File(c.filesDir, "ambiente_ref").apply { mkdirs() }
    fun colaAmbiente(c: Context): Int = ambiente(c).listFiles()?.size ?: 0

    private fun asegurarDiagnostico(c: Context) {
        if (!prefs(c).getBoolean("diagnostico", false)) prefs(c).edit().putBoolean("diagnostico", true).putBoolean("ref_puso_diag", true).apply()
    }

    private fun poner(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("refuerzo", on).apply()
        if (on) asegurarDiagnostico(c)
        else if (prefs(c).getBoolean("ref_puso_diag", false) && !LaboratorioSync.activo(c))
            prefs(c).edit().putBoolean("diagnostico", false).putBoolean("ref_puso_diag", false).apply()
    }

    private fun enviar(c: Context, f: File, hablante: String, dur: String, texto: String, decode: String, rtf: String, eventoUuid: String = ""): Boolean {
        val base = SupabaseAuth.urlBase(c)
        if (base.isEmpty() || !SupabaseAuth.tieneCredencialPara(c, "clave")) { estado = "Falta sesión o Clave"; return false }
        var con: HttpURLConnection? = null
        return try {
            val conn = URL("$base/functions/v1/lab-subir").openConnection() as HttpURLConnection
            con = conn
            conn.requestMethod = "POST"; conn.connectTimeout = 20000; conn.readTimeout = 60000; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "audio/wav")
            if (!SupabaseAuth.aplicarAuth(c, conn, "x-mi-token", "clave")) { estado = "Falta sesión o Clave"; return false }
            conn.setRequestProperty("x-archivo", f.name)
            conn.setRequestProperty("x-hablante", hablante)
            conn.setRequestProperty("x-dur", dur)
            conn.setRequestProperty("x-decode", decode)
            conn.setRequestProperty("x-rtf", rtf)
            conn.setRequestProperty("x-texto", URLEncoder.encode(texto.take(1200), "UTF-8"))
            if (eventoUuid.isNotEmpty()) conn.setRequestProperty("x-evento-id", eventoUuid)
            conn.outputStream.use { it.write(f.readBytes()) }
            val codigo = conn.responseCode
            (if (codigo in 200..299) conn.inputStream else conn.errorStream)?.close()
            val ok = codigo in 200..299
            if (ok) prefs(c).edit().putString("ref_dia", hoy()).putInt("ref_n", usados(c) + 1).apply()
            estado = if (ok) "Subiendo bien" else "Error HTTP $codigo"
            ok
        } catch (e: Exception) { estado = "Error: ${e.message}"; false }
        finally { try { con?.disconnect() } catch (_: Exception) {} }
    }

    fun pasada(c: Context) {
        if (!activo(c)) return
        // Si el Laboratorio esta activo ya sube los mismos turnos; evita duplicar envios y cuota.
        if (LaboratorioSync.activo(c)) { estado = "En pausa (Laboratorio activo)"; return }
        asegurarDiagnostico(c)
        val viejo = System.currentTimeMillis() - 48 * 3600_000L
        ambiente(c).listFiles()?.filter { it.lastModified() < viejo }?.forEach { it.delete() }
        val propio = prefs(c).getBoolean("ref_puso_diag", false) && !LaboratorioSync.activo(c)
        if (propio) synchronized(LabStorageLock) {
            dir(c).listFiles { f -> f.name.endsWith(".wav") && f.lastModified() < System.currentTimeMillis() - 6 * 3600_000L }?.forEach { it.delete() }
        }
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.getNetworkCapabilities(cm.activeNetwork ?: return) ?: return
        if (!red.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) { estado = "Sin internet"; return }
        val wifiOEth = red.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || red.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (soloWifi(c) && !wifiOEth) { estado = "Esperando Wi-Fi"; return }
        var n = 0
        val registro = File(c.filesDir, "lab_subidos.txt")
        val hechos = synchronized(LabStorageLock) { if (registro.exists()) registro.readLines().toHashSet() else hashSetOf<String>() }
        val csv = File(dir(c), "metricas_diagnostico.csv")
        val lineas = synchronized(LabStorageLock) { if (csv.exists()) csv.readLines().drop(1) else emptyList() }
        for (linea in lineas.asReversed()) {
            if (n >= 4 || usados(c) >= tope(c)) break
            val p = LaboratorioSync.parseCsvLine(linea)
            if (p.size < 10 || p[0] in hechos) continue
            val d = p[2].toFloatOrNull() ?: continue
            val t = p[9].trim()
            val uuid = if (p.size >= 11) p[10].trim() else ""
            if (d < 1f || !(t.isBlank() || d > 12f || (d > 2f && t.length / d < 4f))) continue
            val f = File(dir(c), p[0])
            if (!f.exists()) continue
            if (!enviar(c, f, p[7], p[2], t, p[3], p[4], uuid)) return
            synchronized(LabStorageLock) { registro.appendText(p[0] + "\n") }
            hechos.add(p[0]); n++
            if (propio) synchronized(LabStorageLock) { f.delete() }
        }
        for (f in (ambiente(c).listFiles() ?: return).sortedByDescending { it.name }.take(2)) {
            if (usados(c) >= tope(c) || !enviar(c, f, "ambiente", "10", "", "0", "0")) return
            f.delete()
        }
    }

    fun abrirMenu(a: Activity, alCambiar: () -> Unit = {}) {
        val pendientes = colaAmbiente(a)
        val opciones = arrayOf(
            if (activo(a)) "Apagar refuerzo" else "Activar refuerzo (incluye voces de otros)",
            if (soloWifi(a)) "Solo Wi-Fi: SÍ" else "Solo Wi-Fi: NO",
            "Tope diario: ${tope(a)} clips (recomendado: 50)")
        AlertDialog.Builder(a).setTitle("Refuerzo: ${usados(a)}/${tope(a)} hoy · $pendientes en cola")
            .setMessage(estado)
            .setItems(opciones) { _, i ->
                when (i) {
                    0 -> {
                        poner(a, !activo(a))
                        android.widget.Toast.makeText(a, "Detén e inicia la escucha para aplicar el cambio", android.widget.Toast.LENGTH_LONG).show()
                    }
                    1 -> prefs(a).edit().putBoolean("refuerzo_wifi", !soloWifi(a)).apply()
                    else -> prefs(a).edit().putInt("refuerzo_tope", when (tope(a)) { 50 -> 100; 100 -> 200; else -> 50 }).apply()
                }
                alCambiar()
            }.show()
    }

    private val buf = ShortArray(160000) // bufer circular de 10 s @ 16 kHz
    private var writePos = 0
    private var filled = 0
    private var muestrasDesdeEval = 0
    private var piso = 1000.0
    private var ultimo = 0L
    private var ultimoVozMs = 0L

    /** Con el Laboratorio activado ya muestrea SonidoAmbiente, así que aquí no se duplica. */
    fun recibir(frame: ShortArray) {
        val c = SonidoAmbiente.ctx ?: return
        if (!activo(c) || LaboratorioSync.activo(c)) return
        val ahora = System.currentTimeMillis()
        if (OidoForegroundService.captandoVozActiva) ultimoVozMs = ahora

        for (s in frame) {
            buf[writePos] = s
            writePos = (writePos + 1) % buf.size
            if (filled < buf.size) filled++
        }
        muestrasDesdeEval += frame.size
        if (filled < buf.size || muestrasDesdeEval < 32000) return
        muestrasDesdeEval = 0
        if (OidoForegroundService.captandoVozActiva || ahora - ultimoVozMs < 2000L) return

        var acc = 0.0
        var i = 0
        while (i < buf.size) {
            val s = buf[i].toDouble()
            acc += s * s
            i += 4
        }
        val rms = sqrt(acc / (buf.size / 4))
        piso = minOf(rms, piso * 1.05 + 1.0)
        val llamativo = rms > maxOf(150.0, piso * 1.8)
        if (ahora - ultimo < 60_000L || (!llamativo && ahora - ultimo < 600_000L)) return
        ultimo = ahora
        val copia = ShortArray(buf.size)
        val tail = buf.size - writePos
        System.arraycopy(buf, writePos, copia, 0, tail)
        System.arraycopy(buf, 0, copia, tail, writePos)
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
