package com.k2fsa.sherpa.onnx

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.DataOutputStream
import java.io.File
import java.util.Locale

/** Logo: cinco barras de onda, igual que el icono de la app. */
class LogoOndas(ctx: Context) : View(ctx) {
    private val pincel = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val xs = floatArrayOf(0.2f, 0.35f, 0.5f, 0.65f, 0.8f)
    private val alturas = floatArrayOf(0.22f, 0.46f, 0.66f, 0.46f, 0.22f)
    private val colores = intArrayOf(
        Color.parseColor("#A78BFA"), Color.parseColor("#22D3EE"), Color.parseColor("#67E8F9"),
        Color.parseColor("#22D3EE"), Color.parseColor("#A78BFA")
    )
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        pincel.strokeWidth = w * 0.09f
        for (i in 0 until 5) {
            pincel.color = colores[i]
            val x = w * xs[i]
            val mitad = h * alturas[i] / 2f
            canvas.drawLine(x, h / 2f - mitad, x, h / 2f + mitad, pincel)
        }
    }
}

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var indicadorVivoText: TextView
    private lateinit var entornoVivoText: TextView
    private lateinit var feedScrollView: ScrollView
    private lateinit var feedContainer: LinearLayout
    private lateinit var configContainer: LinearLayout
    private lateinit var btnToggleConfig: Button
    private lateinit var btnAmpliarVentana: Button
    private lateinit var btnRefuerzo: Button
    private lateinit var bannerHuella: TextView

    private val prefsRef: SharedPreferences by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var grabandoVoz = false
    @Volatile private var tieneHuellaCache = false
    private var ultimaVersionRenderizada = -1L
    private var configVisible = true
    private var ventanaAmpliada = false

    private val refrescoUi = object : Runnable {
        override fun run() {
            val tieneHuella = tieneHuellaCache
            bannerHuella.visibility = if (tieneHuella) View.GONE else View.VISIBLE
            actualizarBotonRefuerzo()
            if (!grabandoVoz) {
                val vozInfo = if (tieneHuella) "Huella vocal: Lista" else "Huella vocal: Sin grabar"
                val agcTxt = if (Ajustes.activo(prefsRef, "agc_activo"))
                    String.format(Locale.US, "%.1fx", OidoForegroundService.gananciaActiva) else "OFF"
                var texto = "$vozInfo · AGC: $agcTxt (Ruido: ${OidoForegroundService.nivelRuidoEtiqueta})" +
                    "\nEstado: ${OidoForegroundService.ultimoEstado}\nNube: ${OidoForegroundService.ultimoEnvio}"
                if (OidoForegroundService.metricas.isNotEmpty()) texto += "\n${OidoForegroundService.metricas}"
                statusText.text = texto
            }
            if (OidoForegroundService.captandoVozActiva) {
                indicadorVivoText.text = "● CAPTURANDO FRASE EN CURSO..."
                indicadorVivoText.setTextColor(Color.parseColor("#38BDF8"))
            } else if (OidoForegroundService.corriendo.get()) {
                indicadorVivoText.text = "● ESCUCHANDO EN VIVO"
                indicadorVivoText.setTextColor(Color.parseColor("#10B981"))
            } else {
                indicadorVivoText.text = "○ SERVICIO DETENIDO"
                indicadorVivoText.setTextColor(Color.parseColor("#94A3B8"))
            }
            entornoVivoText.text = "Entorno: ${OidoForegroundService.entornoActual}"
            val vActual = OidoForegroundService.versionFeed
            if (vActual != ultimaVersionRenderizada) { ultimaVersionRenderizada = vActual; renderizarHistorialVivo() }
            handler.postDelayed(this, 600L)
        }
    }

    private fun actualizarBotonRefuerzo() {
        val on = Refuerzo.activo(this)
        btnRefuerzo.text = if (on) "Refuerzo: SÍ" else "Refuerzo: NO"
        btnRefuerzo.background = fondo(if (on) UiTema.OK else "#475569", 8f)
    }

    private fun fondo(colorHex: String, radioDp: Float, bordeHex: String? = null): GradientDrawable =
        UiTema.fondo(this, colorHex, radioDp, bordeHex)

    private fun dp(valor: Int): Int = UiTema.dp(this, valor)

    private fun boton(t: String, color: String, peso: Float, margenDer: Boolean, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 12f; setTextColor(Color.WHITE); background = fondo(color, 8f)
        minHeight = dp(40)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, peso).apply { if (margenDer) rightMargin = dp(6) }
        setOnClickListener { accion() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureStore.migrarLegacy(this)
        tieneHuellaCache = File(filesDir, "mi_voz.vec").exists()
        val prefs = prefsRef
        configVisible = !OidoForegroundService.corriendo.get()
        ventanaAmpliada = !configVisible

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiTema.BG))
            setPadding(dp(14), dp(18), dp(14), dp(14))
            fitsSystemWindows = true
        }

        // Encabezado con logo
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(10))
        }
        val logo = LogoOndas(this).apply {
            background = fondo("#0B1220", 12f, "#1E293B")
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(10) }
        }
        val titulos = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = "Oido Memoria"; textSize = 21f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC"))
            })
            addView(TextView(context).apply {
                text = "Escucha · Memoria · Agente"; textSize = 12f; setTextColor(Color.parseColor("#22D3EE"))
            })
        }
        btnToggleConfig = Button(this).apply {
            text = if (configVisible) "Ocultar ajustes" else "Mostrar ajustes"
            textSize = 11f; setTextColor(Color.parseColor("#E2E8F0")); background = fondo("#1E293B", 8f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                configVisible = !configVisible
                ventanaAmpliada = !configVisible
                configContainer.visibility = if (configVisible) View.VISIBLE else View.GONE
                text = if (configVisible) "Ocultar ajustes" else "Mostrar ajustes"
                btnAmpliarVentana.text = if (ventanaAmpliada) "Normal" else "Ampliar"
            }
        }
        headerRow.addView(logo); headerRow.addView(titulos); headerRow.addView(btnToggleConfig)
        root.addView(headerRow)

        // Accesos principales, siempre visibles
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(6)) }
        navRow.addView(boton("Agente", "#0891B2", 1.3f, true) { startActivity(Intent(this@MainActivity, AgenteActivity::class.java)) }.apply {
            contentDescription = "Abrir agente de chat y escucha"
            textSize = 13f; setPadding(dp(6), dp(8), dp(6), dp(8))
        })
        navRow.addView(boton("Lab", "#6D28D9", 0.9f, true) { startActivity(Intent(this@MainActivity, LaboratorioActivity::class.java)) }.apply {
            contentDescription = "Abrir laboratorio"
            textSize = 12.5f; setPadding(dp(6), dp(8), dp(6), dp(8))
        })
        navRow.addView(boton("Métricas", "#7C3AED", 1f, true) { startActivity(Intent(this@MainActivity, MetricasActivity::class.java)) }.apply {
            contentDescription = "Abrir métricas en vivo"
            textSize = 12.5f; setPadding(dp(6), dp(8), dp(6), dp(8))
        })
        navRow.addView(boton("Ajustes", "#0F766E", 1f, false) { startActivity(Intent(this@MainActivity, AjustesActivity::class.java)) }.apply {
            contentDescription = "Abrir ajustes"
            textSize = 12.5f; setPadding(dp(6), dp(8), dp(6), dp(8))
        })
        root.addView(navRow)

        bannerHuella = TextView(this).apply {
            text = "Sin huella vocal: graba «2. Mi voz (8s)» para distinguir tu voz de otras personas."
            textSize = 12f; setTextColor(Color.parseColor("#FDE68A"))
            background = fondo("#451A03", 8f, "#D97706")
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = if (tieneHuellaCache) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        root.addView(bannerHuella)

        configContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (configVisible) View.VISIBLE else View.GONE
            background = fondo("#111827", 12f, "#1F2937")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val sesionInfo = TextView(this).apply {
            val correo = SupabaseAuth.emailUsuario(this@MainActivity)
            text = if (SupabaseAuth.tieneSesion(this@MainActivity)) "Sesión Auth activa: ${correo.ifEmpty { "usuario" }} (cifrada en Keystore)"
                else "Acceso Supabase Auth (sin secretos en el APK)"
            textSize = 11.5f
            setTextColor(Color.parseColor(if (SupabaseAuth.tieneSesion(this@MainActivity)) "#34D399" else "#94A3B8"))
            setPadding(0, 0, 0, dp(4))
        }
        val inputEmail = EditText(this).apply {
            hint = "Correo Supabase Auth"; setText(SupabaseAuth.emailUsuario(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            textSize = 13f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val inputPass = EditText(this).apply {
            hint = "Contraseña Supabase Auth"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val inputUrl = EditText(this).apply {
            hint = "URL Supabase (https://xxxx.supabase.co)"
            setText(SupabaseAuth.urlBase(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 12.5f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val inputClave = EditText(this).apply {
            hint = "Clave legacy (opcional si usas Auth)"; setText(SecureStore.leer(this@MainActivity, "clave"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 12.5f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val fila1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
        fila1.addView(boton("1. Entrar (Auth)", "#2563EB", 1.1f, true) {
            val urlVal = inputUrl.text.toString().trim().trimEnd('/').ifEmpty { SupabaseAuth.DEFAULT_URL }
            val emailVal = inputEmail.text.toString().trim()
            val passVal = inputPass.text.toString()
            val claveVal = inputClave.text.toString().trim()
            if (!urlVal.startsWith("https://")) {
                Toast.makeText(this@MainActivity, "Ingresa una URL https:// válida.", Toast.LENGTH_LONG).show()
                return@boton
            }
            prefs.edit().putString("supabase_url", urlVal).apply()
            if (claveVal.isNotEmpty()) SecureStore.guardar(this@MainActivity, "clave", claveVal)
            if (emailVal.isNotEmpty() && passVal.isNotEmpty()) {
                sesionInfo.text = "Iniciando sesión..."
                Thread {
                    val (ok, msg) = SupabaseAuth.iniciarSesion(this@MainActivity, emailVal, passVal)
                    runOnUiThread {
                        sesionInfo.text = if (ok) "Sesión Auth activa: $emailVal (cifrada en Keystore)" else "Error Auth: $msg"
                        sesionInfo.setTextColor(Color.parseColor(if (ok) "#34D399" else "#FCA5A5"))
                        if (ok) {
                            inputPass.setText("")
                            OidoForegroundService.ultimoEnvio = "Sesión Auth activa"
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }.start()
            } else {
                OidoForegroundService.ultimoEnvio = "Configuración guardada"
                Toast.makeText(this@MainActivity, "Configuración guardada", Toast.LENGTH_SHORT).show()
            }
        })
        fila1.addView(boton("2. Mi voz (8s)", "#4F46E5", 0.9f, false) { if (verificarPermisos()) grabarHuellaVocal() })

        val fila2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, 0) }
        fila2.addView(boton("3. Iniciar escucha", "#059669", 1.2f, true) {
            if (verificarPermisos()) {
                val i = Intent(this@MainActivity, OidoForegroundService::class.java).apply { action = OidoForegroundService.ACTION_START }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            }
        })
        fila2.addView(boton("Detener", "#DC2626", 0.7f, true) {
            startService(Intent(this@MainActivity, OidoForegroundService::class.java).apply { action = OidoForegroundService.ACTION_STOP })
        })
        btnRefuerzo = boton("Refuerzo: NO", "#475569", 0.9f, false) {
            Refuerzo.abrirMenu(this@MainActivity) { actualizarBotonRefuerzo() }
        }
        fila2.addView(btnRefuerzo)
        actualizarBotonRefuerzo()

        configContainer.addView(sesionInfo)
        configContainer.addView(inputEmail); configContainer.addView(inputPass)
        configContainer.addView(inputUrl); configContainer.addView(inputClave)
        configContainer.addView(fila1); configContainer.addView(fila2)
        root.addView(configContainer)

        val ventanaViva = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = fondo("#111827", 14f, "#334155")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val barra = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(6)) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        indicadorVivoText = TextView(this).apply {
            text = "○ SERVICIO DETENIDO"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#94A3B8"))
        }
        entornoVivoText = TextView(this).apply {
            text = "Entorno: Interior / esperando audio"; textSize = 12f; setTextColor(Color.parseColor("#CBD5E1"))
        }
        col.addView(indicadorVivoText); col.addView(entornoVivoText)
        btnAmpliarVentana = Button(this).apply {
            text = if (ventanaAmpliada) "Normal" else "Ampliar"
            textSize = 11f; setTextColor(Color.parseColor("#93C5FD")); background = fondo("#1E293B", 8f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            setOnClickListener {
                ventanaAmpliada = !ventanaAmpliada
                configVisible = !ventanaAmpliada
                configContainer.visibility = if (configVisible) View.VISIBLE else View.GONE
                btnToggleConfig.text = if (configVisible) "Ocultar ajustes" else "Mostrar ajustes"
                text = if (ventanaAmpliada) "Normal" else "Ampliar"
            }
        }
        val btnLimpiar = Button(this).apply {
            text = "Limpiar"; textSize = 11f; setTextColor(Color.parseColor("#FCA5A5")); background = fondo("#1E293B", 8f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { OidoForegroundService.limpiarHistorialVivo() }
        }
        barra.addView(col); barra.addView(btnAmpliarVentana); barra.addView(btnLimpiar)
        ventanaViva.addView(barra)
        ventanaViva.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { bottomMargin = dp(8) }
        })
        feedScrollView = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        feedContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(12)) }
        feedScrollView.addView(feedContainer)
        ventanaViva.addView(feedScrollView)
        root.addView(ventanaViva)

        statusText = TextView(this).apply {
            textSize = 11.5f; setTextColor(Color.parseColor("#94A3B8"))
            background = fondo("#111827", 10f, "#1F2937"); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        root.addView(statusText)
        setContentView(root)
        verificarPermisos()
    }

    override fun onResume() {
        super.onResume()
        tieneHuellaCache = File(filesDir, "mi_voz.vec").exists()
        handler.removeCallbacks(refrescoUi)
        if (BloqueoApp.necesitaBloqueo(this)) {
            BloqueoApp.solicitar(
                this,
                onOk = { handler.post(refrescoUi) },
                onFail = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); finish() }
            )
            return
        }
        handler.post(refrescoUi)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (BloqueoApp.manejarResultado(
                requestCode, resultCode,
                onOk = { handler.post(refrescoUi) },
                onFail = { finish() }
            )
        ) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onPause() {
        handler.removeCallbacks(refrescoUi)
        super.onPause()
    }

    private fun renderizarHistorialVivo() {
        val entradas = OidoForegroundService.obtenerHistorialVivo()
        val estabaAbajo = !feedScrollView.canScrollVertically(1)
        feedContainer.removeAllViews()
        if (entradas.isEmpty()) {
            feedContainer.addView(TextView(this).apply {
                text = "Aquí aparecerán en tiempo real las frases completas (sin cortes) y su interpretación contextual en cuanto empieces a hablar..."
                textSize = 14f; setTextColor(Color.parseColor("#64748B")); setPadding(dp(8), dp(16), dp(8), dp(16))
            })
            return
        }
        for (item in entradas) {
            val colorAcento = when (item.hablante) { "yo" -> "#34D399"; "otro" -> "#FBBF24"; else -> "#93C5FD" }
            val tarjeta = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = fondo("#1E293B", 10f, "#334155")
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            tarjeta.addView(View(this).apply {
                background = fondo(colorAcento, 2f)
                layoutParams = LinearLayout.LayoutParams(dp(4), LinearLayout.LayoutParams.MATCH_PARENT).apply { topMargin = dp(8); bottomMargin = dp(8); leftMargin = dp(8) }
            })
            val cuerpo = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(9), dp(11), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val metaRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(5)) }
            val sufijo = if (item.persona > 0) " P${item.persona}" else ""
            val (etiqueta, bgBadge, fgBadge) = when (item.hablante) {
                "yo" -> Triple("TÚ · ${item.confianza}%", "#064E3B", "#34D399")
                "otro" -> Triple("INTERLOCUTOR$sufijo · ${item.confianza}%", "#451A03", "#FBBF24")
                else -> Triple("VOZ DETECTADA$sufijo", "#1E3A8A", "#93C5FD")
            }
            metaRow.addView(TextView(this).apply {
                text = etiqueta; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(fgBadge)); background = fondo(bgBadge, 6f); setPadding(dp(7), dp(2), dp(7), dp(2))
            })
            metaRow.addView(TextView(this).apply {
                text = item.hora; textSize = 11f; setTextColor(Color.parseColor("#94A3B8")); gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            cuerpo.addView(metaRow)
            cuerpo.addView(TextView(this).apply {
                text = item.texto; textSize = 16f; setTextColor(Color.parseColor("#F8FAFC"))
                setLineSpacing(dp(3).toFloat(), 1.12f); setTextIsSelectable(true); setPadding(0, 0, 0, dp(7))
            })
            cuerpo.addView(TextView(this).apply {
                text = "Interpretación: ${item.interpretacion}"; textSize = 12.5f; setTextColor(Color.parseColor("#BAE6FD"))
                background = fondo("#0F172A", 7f); setPadding(dp(8), dp(5), dp(8), dp(5))
            })
            tarjeta.addView(cuerpo)
            feedContainer.addView(tarjeta)
        }
        if (estabaAbajo || entradas.size <= 2) feedScrollView.post { feedScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onDestroy() { handler.removeCallbacks(refrescoUi); super.onDestroy() }

    private fun verificarPermisos(): Boolean {
        val faltantes = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) faltantes.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            faltantes.add("android.permission.POST_NOTIFICATIONS")
        if (faltantes.isNotEmpty()) { requestPermissions(faltantes.toTypedArray(), 100); return false }
        return true
    }

    private fun grabarHuellaVocal() {
        if (grabandoVoz) return
        grabandoVoz = true
        val estabaCorriendo = OidoForegroundService.corriendo.get()
        if (estabaCorriendo) {
            startService(Intent(this, OidoForegroundService::class.java).apply { action = OidoForegroundService.ACTION_STOP })
        }
        statusText.text = "Habla normal durante 8 segundos..."
        Thread {
            var recorder: AudioRecord? = null
            var extractor: SpeakerEmbeddingExtractor? = null
            try {
                if (estabaCorriendo) Thread.sleep(300L)
                val sampleRate = 16000
                val totalSamples = sampleRate * 8
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, totalSamples * 2))
                recorder = r
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("No se pudo inicializar el micrófono")
                }
                val shorts = ShortArray(totalSamples)
                r.startRecording()
                var leidos = 0
                var ultimoRest = -1
                while (leidos < totalSamples) {
                    val n = r.read(shorts, leidos, minOf(2048, totalSamples - leidos))
                    if (n < 0) throw IllegalStateException("Error de lectura de audio ($n)")
                    if (n == 0) continue
                    leidos += n
                    val rest = ((totalSamples - leidos + sampleRate - 1) / sampleRate).coerceIn(0, 8)
                    if (rest != ultimoRest) {
                        ultimoRest = rest
                        runOnUiThread { statusText.text = "Grabando tu voz... faltan $rest s" }
                    }
                }
                r.stop(); r.release(); recorder = null
                runOnUiThread { statusText.text = "Calculando huella vocal..." }
                val floats = FloatArray(totalSamples) { i -> shorts[i] / 32768.0f }
                val ext = SpeakerEmbeddingExtractor(
                    assetManager = assets,
                    config = SpeakerEmbeddingExtractorConfig(
                        model = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx", numThreads = 1, provider = "cpu")
                )
                extractor = ext
                val stream = ext.createStream()
                val emb = try {
                    stream.acceptWaveform(floats, sampleRate)
                    stream.inputFinished()
                    ext.compute(stream)
                } finally { stream.release() }
                DataOutputStream(File(filesDir, "mi_voz.vec").outputStream()).use { dos ->
                    dos.writeInt(emb.size)
                    for (v in emb) dos.writeFloat(v)
                }
                tieneHuellaCache = true
                runOnUiThread {
                    grabandoVoz = false
                    OidoForegroundService.ultimoEstado = "Huella guardada. Reinicia la escucha para aplicarla."
                    Toast.makeText(this@MainActivity, "Huella vocal guardada", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    grabandoVoz = false
                    OidoForegroundService.ultimoEstado = "Error al grabar huella: ${e.message}"
                    Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                try { if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() } catch (_: Throwable) {}
                try { recorder?.release() } catch (_: Throwable) {}
                try { extractor?.release() } catch (_: Throwable) {}
                if (estabaCorriendo) {
                    val i = Intent(this@MainActivity, OidoForegroundService::class.java).apply { action = OidoForegroundService.ACTION_START }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
                }
            }
        }.start()
    }
}
