package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.LinkedList
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class TurnoMetrica(val hora: String, val durSec: Float, val decodeMs: Long, val rtf: Float,
                   val hablante: String, val persona: Int, val valido: Boolean, val texto: String)

object MetricasGlobales {
    val inicioMs = AtomicLong(System.currentTimeMillis())
    val segmentos = AtomicLong(0L)
    val segmentosValidos = AtomicLong(0L)
    val segmentosFiltrados = AtomicLong(0L)
    val eventosSonido = AtomicLong(0L)
    val tagVentanas = AtomicLong(0L)
    val tagDescRms = AtomicLong(0L)
    val tagDescCola = AtomicLong(0L)
    val tagDescAsr = AtomicLong(0L)
    val tagConVoz = AtomicLong(0L)
    val asrDescCola = AtomicLong(0L)
    val hablYo = AtomicLong(0L)
    val hablOtro = AtomicLong(0L)
    val hablSinHuella = AtomicLong(0L)
    val enviados = AtomicLong(0L)
    val apartadosSesion = AtomicLong(0L)
    val sumaDecodeMs = AtomicLong(0L)
    val sumaDurMs = AtomicLong(0L)
    val maxDecodeMs = AtomicLong(0L)
    @Volatile var ultimoDecodeMs = 0L
    @Volatile var ultimoRtf = 0f
    @Volatile var rtfSuavizado = 0f
    @Volatile var perdidaCaptura = 0f
    @Volatile var colaDescartada = 0f
    @Volatile var colaAudio = 0
    @Volatile var personas = 0
    @Volatile var pendientes = 0
    @Volatile var apartadosDb = 0
    @Volatile var wavsDiagnostico = 0
    @Volatile var ultimoErrorNube = ""
    private val lock = Any()
    private val turnos = LinkedList<TurnoMetrica>()

    fun reiniciar() {
        inicioMs.set(System.currentTimeMillis())
        for (a in listOf(segmentos, segmentosValidos, segmentosFiltrados, eventosSonido, tagVentanas, tagDescRms,
            tagDescCola, tagDescAsr, tagConVoz, asrDescCola, hablYo, hablOtro,
            hablSinHuella, enviados, apartadosSesion, sumaDecodeMs, sumaDurMs, maxDecodeMs)) a.set(0L)
        ultimoDecodeMs = 0L; ultimoRtf = 0f; ultimoErrorNube = ""
        synchronized(lock) { turnos.clear() }
    }

    fun registrarTurno(t: TurnoMetrica) {
        segmentos.incrementAndGet()
        sumaDecodeMs.addAndGet(t.decodeMs)
        sumaDurMs.addAndGet((t.durSec * 1000f).toLong())
        if (t.decodeMs > maxDecodeMs.get()) maxDecodeMs.set(t.decodeMs)
        ultimoDecodeMs = t.decodeMs
        ultimoRtf = t.rtf
        if (t.valido) {
            segmentosValidos.incrementAndGet()
            when (t.hablante) {
                "yo" -> hablYo.incrementAndGet()
                "otro" -> hablOtro.incrementAndGet()
                else -> hablSinHuella.incrementAndGet()
            }
            if (t.persona > personas) personas = t.persona
        } else segmentosFiltrados.incrementAndGet()
        synchronized(lock) { turnos.addLast(t); while (turnos.size > 30) turnos.removeFirst() }
    }

    fun ultimosTurnos(): List<TurnoMetrica> { synchronized(lock) { return turnos.toList() } }

    fun resumenTexto(): String {
        val sb = StringBuilder()
        val seg = segmentos.get()
        val rtfProm = if (sumaDurMs.get() > 0L) sumaDecodeMs.get().toFloat() / sumaDurMs.get().toFloat() else 0f
        val decProm = if (seg > 0L) sumaDecodeMs.get() / seg else 0L
        val min = (System.currentTimeMillis() - inicioMs.get()) / 60000L
        sb.append("== SERVICIO ==\nEstado: ").append(OidoForegroundService.ultimoEstado)
            .append("\nEscuchando: ").append(if (OidoForegroundService.corriendo.get()) "SI" else "NO")
            .append("\nContadores desde hace ").append(min).append(" min\nEntorno: ")
            .append(OidoForegroundService.entornoActual).append("\n\n")
        sb.append("== CAPTURA DE AUDIO ==\n")
        sb.append(String.format(Locale.US, "Audio perdido por Android: %.1f%%\nCola llena (descartado): %.1f%%\n", perdidaCaptura, colaDescartada))
        sb.append("Frames esperando proceso: ").append(colaAudio).append("\n\n")
        sb.append("== AGC / RUIDO ==\n")
        sb.append(String.format(Locale.US, "Ganancia actual: %.2fx | Ruido: %s\n\n", OidoForegroundService.gananciaActiva, OidoForegroundService.nivelRuidoEtiqueta))
        sb.append("== TRANSCRIPCION ==\nTurnos: ").append(seg).append(" (validos ").append(segmentosValidos.get())
            .append(", filtrados ").append(segmentosFiltrados.get()).append(")\n")
        sb.append(String.format(Locale.US, "Decodificacion: ultima %d ms | prom %d ms | max %d ms\n", ultimoDecodeMs, decProm, maxDecodeMs.get()))
        sb.append(String.format(Locale.US, "RTF: ultimo %.2f | promedio %.2f | suavizado %.2f\n", ultimoRtf, rtfProm, rtfSuavizado))
        sb.append("(RTF mayor a 1.0 = transcribe mas lento que el tiempo real)\n\n")
        sb.append("== HABLANTES ==\nTu: ").append(hablYo.get()).append(" | Otros: ").append(hablOtro.get())
            .append(" | Sin huella: ").append(hablSinHuella.get()).append(" | Personas distintas: ").append(personas).append("\n\n")
        sb.append("== SONIDOS ==\nEventos de sonido: ").append(eventosSonido.get())
            .append(" | Ventanas CED: ").append(tagVentanas.get())
            .append(" (con voz: ").append(tagConVoz.get()).append(")\n")
            .append("Descartes CED -> RMS bajo: ").append(tagDescRms.get())
            .append(" | Cola llena: ").append(tagDescCola.get())
            .append(" | ASR atrasado: ").append(tagDescAsr.get()).append("\n")
            .append("Descartes ASR (cola llena): ").append(asrDescCola.get()).append("\n\n")
        sb.append("== NUBE ==\nEnviados OK: ").append(enviados.get()).append(" | Apartados (sesion): ").append(apartadosSesion.get())
            .append("\nEn cola: ").append(pendientes).append(" | Apartados guardados: ").append(apartadosDb)
            .append("\nUltimo envio: ").append(OidoForegroundService.ultimoEnvio)
            .append("\nRefuerzo: ").append(Refuerzo.estado).append('\n')
        if (ultimoErrorNube.isNotEmpty()) sb.append("Ultimo error: ").append(ultimoErrorNube).append('\n')
        sb.append("\n== DIAGNOSTICO ==\n")
        val ruta = OidoForegroundService.rutaDiagnostico
        if (ruta.isEmpty()) sb.append("Inicia la escucha una vez para crear la carpeta.\n") else {
            sb.append("Carpeta: ").append(ruta).append("\nWAV guardados: ").append(wavsDiagnostico).append("\nCSV: metricas_diagnostico.csv\n")
        }
        sb.append("\n== ULTIMOS TURNOS ==\n")
        val lista = ultimosTurnos()
        if (lista.isEmpty()) sb.append("(sin turnos todavia)\n") else for (t in lista.asReversed().take(15)) {
            val corto = if (t.texto.length > 60) t.texto.substring(0, 60) + "..." else t.texto
            sb.append(String.format(Locale.US, "%s %.1fs dec %dms rtf %.2f %s", t.hora, t.durSec, t.decodeMs, t.rtf, t.hablante))
            if (t.persona > 0) sb.append(" P").append(t.persona)
            sb.append(if (t.valido) "" else " [filtrado]").append("\n  ").append(corto).append('\n')
        }
        return sb.toString()
    }
}

class MetricasActivity : Activity() {
    private lateinit var contenido: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var tick = 0
    private val refresco = object : Runnable {
        override fun run() {
            if (tick % 3 == 0) {
                val ruta = OidoForegroundService.rutaDiagnostico
                if (ruta.isNotEmpty()) {
                    Thread {
                        val n = try { synchronized(LabStorageLock) { File(ruta).listFiles()?.count { it.name.endsWith(".wav") } ?: 0 } } catch (_: Throwable) { 0 }
                        MetricasGlobales.wavsDiagnostico = n
                    }.start()
                }
            }
            tick++
            contenido.text = MetricasGlobales.resumenTexto()
            handler.postDelayed(this, 1000L)
        }
    }
    private fun dp(v: Int): Int = UiTema.dp(this, v)
    private fun fondo(color: String, r: Float) = UiTema.fondo(this, color, r)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiTema.BG))
            setPadding(dp(14), dp(18), dp(14), dp(12))
            fitsSystemWindows = true
        }
        raiz.addView(TextView(this).apply {
            text = "Metricas en vivo"; textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC")); setPadding(0, 0, 0, dp(8))
        })
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            background = fondo("#111827", 12f)
        }
        contenido = TextView(this).apply {
            textSize = 12.5f; typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#CBD5E1")); setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        scroll.addView(contenido)
        raiz.addView(scroll)
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        fun boton(t: String, c: String, margenDer: Boolean = true, a: () -> Unit) = Button(this).apply {
            text = t; textSize = 12f; setTextColor(Color.WHITE); background = fondo(c, 8f)
            minHeight = dp(40)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (margenDer) rightMargin = dp(6) }
            setOnClickListener { a() }
        }
        fila.addView(boton("Copiar", "#2563EB") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("metricas", MetricasGlobales.resumenTexto()))
            Toast.makeText(this, "Metricas copiadas", Toast.LENGTH_SHORT).show()
        })
        fila.addView(boton("Reiniciar", "#B45309") { MetricasGlobales.reiniciar(); contenido.text = MetricasGlobales.resumenTexto() })
        fila.addView(boton("Laboratorio", "#7C3AED") { startActivity(Intent(this, LaboratorioActivity::class.java)) })
        fila.addView(boton("Volver", "#475569", margenDer = false) { finish() })
        raiz.addView(fila)
        setContentView(raiz)
    }

    override fun onResume() { super.onResume(); handler.post(refresco) }
    override fun onPause() { handler.removeCallbacks(refresco); super.onPause() }
}
