package com.k2fsa.sherpa.onnx

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class AgenteActivity : Activity() {

    private val prefsRef: SharedPreferences by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private lateinit var scroll: ScrollView
    private lateinit var chat: LinearLayout
    private lateinit var entrada: EditText
    private lateinit var tarjetaToken: LinearLayout
    private lateinit var btnOir: Button
    private lateinit var btnEnviar: Button
    @Volatile private var grabando = false
    @Volatile private var pedirParar = false
    @Volatile private var ocupado = false
    @Volatile private var cancelado = false
    @Volatile private var conexionActiva: HttpURLConnection? = null
    @Volatile private var escuchaPausadaPorAgente = false
    private val destruida = AtomicBoolean(false)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fondo(hex: String, radio: Float, borde: String? = null) = GradientDrawable().apply {
        setColor(Color.parseColor(hex)); cornerRadius = radio * resources.displayMetrics.density
        if (borde != null) setStroke(dp(1), Color.parseColor(borde))
    }

    private fun boton(t: String, color: String, peso: Float, margenDer: Boolean, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 12f; setTextColor(Color.WHITE); background = fondo(color, 8f)
        minHeight = dp(40)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, peso).apply { if (margenDer) rightMargin = dp(6) }
        setOnClickListener { accion() }
    }

    private fun botonChico(t: String, desc: String, color: String, accion: () -> Unit) = Button(this).apply {
        text = t; contentDescription = desc; textSize = 14f; setTextColor(Color.WHITE); background = fondo(color, 10f)
        minHeight = dp(44); minWidth = dp(44)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) }
        setOnClickListener { accion() }
    }

    private fun botonCabecera(t: String, desc: String, colorTexto: String, colorFondo: String = "#1E293B", accion: () -> Unit) = Button(this).apply {
        text = t; contentDescription = desc; textSize = 10.5f; setTextColor(Color.parseColor(colorTexto)); background = fondo(colorFondo, 8f)
        minHeight = dp(36); minWidth = dp(36)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) }
        setOnClickListener { accion() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(14), dp(18), dp(14), dp(12))
            fitsSystemWindows = true
        }

        val cabecera = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(8)) }
        val titulos = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply { text = "Agente"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC")) })
            addView(TextView(context).apply { text = "Requiere internet · Análisis musical local"; textSize = 11f; setTextColor(Color.parseColor("#22D3EE")) })
        }
        cabecera.addView(titulos)
        cabecera.addView(botonCabecera("Vivo", "Abrir conversación en vivo", "#FFFFFF", "#DC2626") {
            if (!grabando && !ocupado) Vivo.abrir(this)
        })
        cabecera.addView(botonCabecera("Chats", "Ver conversaciones guardadas", "#E2E8F0") { mostrarChats() })
        cabecera.addView(botonCabecera("Nueva", "Iniciar nueva conversación", "#E2E8F0") { nuevaConversacion() })
        cabecera.addView(botonCabecera("Token", "Configurar token del agente", "#E2E8F0") {
            tarjetaToken.visibility = if (tarjetaToken.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        cabecera.addView(botonCabecera("✕", "Cerrar agente", "#FCA5A5") { finish() })
        root.addView(cabecera)

        val tieneCred = SupabaseAuth.tieneCredencialPara(this, "cerebro_token")
        tarjetaToken = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = fondo("#111827", 12f, "#1F2937")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = if (tieneCred) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val inputToken = EditText(this).apply {
            hint = "Token del agente (LEARNYOU_TOKEN, opcional si iniciaste sesión)"
            setText(SecureStore.leer(this@AgenteActivity, "cerebro_token"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val filaToken = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filaToken.addView(boton("Guardar token", "#2563EB", 1f, false) {
            val tok = inputToken.text.toString().trim()
            if (tok.isEmpty()) { burbuja("El token no puede estar vacío.", false); return@boton }
            SecureStore.guardar(this@AgenteActivity, "cerebro_token", tok)
            tarjetaToken.visibility = View.GONE
            burbuja("Token guardado (cifrado en Keystore).", false)
        })
        tarjetaToken.addView(inputToken); tarjetaToken.addView(filaToken)
        root.addView(tarjetaToken)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            background = fondo("#111827", 14f, "#334155")
            setPadding(dp(10), dp(10), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        chat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(chat)
        root.addView(scroll)

        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(4)) }
        chips.addView(boton("Análisis de hoy", "#1E293B", 1.3f, true) {
            enviarTexto("Haz un análisis amplio y profundo de mi día de hoy: panorama, momentos clave, emociones, pendientes y observaciones. Si hoy no hay datos, analiza el último día con datos.")
        })
        chips.addView(boton("Importante", "#1E293B", 1f, true) {
            enviarTexto("¿Qué fue lo más importante que se dijo en los últimos días y qué tareas o compromisos quedaron pendientes?")
        })
        chips.addView(boton("Sonidos", "#1E293B", 1f, false) {
            enviarTexto("¿Qué sonidos no verbales se detectaron en el último día con datos y cuándo?")
        })
        root.addView(chips)

        val filaEntrada = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        entrada = EditText(this).apply {
            hint = "Pregunta, o pulsa 🎧 para escuchar y medir música"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 4; textSize = 14f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
            background = fondo("#111827", 12f, "#334155"); setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { enviarTexto(text.toString().trim()); true } else false
            }
        }
        filaEntrada.addView(entrada)
        btnOir = botonChico("🎧", "Escuchar audio ahora con analizador musical", "#7C3AED") { alternarEscucha() }
        filaEntrada.addView(btnOir)
        btnEnviar = botonChico("Enviar", "Enviar pregunta al agente", "#0EA5E9") {
            if (ocupado && !grabando) cancelarPeticion() else enviarTexto(entrada.text.toString().trim())
        }
        filaEntrada.addView(btnEnviar)
        root.addView(filaEntrada)

        setContentView(root)
        val conv = prefsRef.getString("conv_actual", "") ?: ""
        if (conv.isNotEmpty() && tokenGuardado.isNotEmpty() && conectado()) cargarConversacion(conv) else saludo()
    }

    override fun onDestroy() {
        destruida.set(true)
        pedirParar = true
        cancelado = true
        try { conexionActiva?.disconnect() } catch (_: Throwable) {}
        if (escuchaPausadaPorAgente) {
            restaurarEscuchaContinua()
        }
        super.onDestroy()
    }

    private fun servicioOido(accion: String) {
        val i = Intent(this, OidoForegroundService::class.java).setAction(accion)
        if (accion == OidoForegroundService.ACTION_START && Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun restaurarEscuchaContinua() {
        escuchaPausadaPorAgente = false
        try { servicioOido(OidoForegroundService.ACTION_START) } catch (_: Throwable) {}
    }

    private fun uiSegura(accion: () -> Unit) {
        if (!destruida.get() && !isFinishing) runOnUiThread { if (!destruida.get() && !isFinishing) accion() }
    }

    private fun actualizarBotonEnviar() {
        if (ocupado && !grabando) {
            btnEnviar.text = "Cancelar"
            btnEnviar.contentDescription = "Cancelar solicitud en curso"
            btnEnviar.background = fondo("#B45309", 10f)
        } else {
            btnEnviar.text = "Enviar"
            btnEnviar.contentDescription = "Enviar pregunta al agente"
            btnEnviar.background = fondo("#0EA5E9", 10f)
        }
    }

    private fun cancelarPeticion() {
        cancelado = true
        try { conexionActiva?.disconnect() } catch (_: Throwable) {}
        ocupado = false
        actualizarBotonEnviar()
        burbuja("Solicitud cancelada.", false)
    }

    private fun saludo() {
        burbuja("Soy tu agente y funciono con internet. Tus conversaciones se guardan: toca Chats para retomar una anterior. Puedo analizar tu día, buscar en la web y escuchar audio nuevo con medición acústica/musical local (notas, Hz, acordes, progresión y BPM): pulsa 🎧 para empezar y ⏹ para analizar.", false)
    }

    private fun formatearMarkdown(t: String): CharSequence {
        val sb = SpannableStringBuilder()
        val lineas = t.trim().split("\n")
        for ((idx, cruda) in lineas.withIndex()) {
            var linea = cruda
            var boldLinea = false
            if (linea.matches(Regex("^\\s*#{1,4}\\s+.*"))) {
                linea = linea.replaceFirst(Regex("^\\s*#{1,4}\\s+"), "")
                boldLinea = true
            } else if (linea.matches(Regex("^\\s*[*-]\\s+.*"))) {
                linea = linea.replaceFirst(Regex("^\\s*[*-]\\s+"), "• ")
            }
            val iniLinea = sb.length
            var pos = 0
            while (pos < linea.length) {
                val bIni = linea.indexOf("**", pos)
                val cIni = linea.indexOf('`', pos)
                val next = when {
                    bIni >= 0 && (cIni < 0 || bIni < cIni) -> bIni
                    cIni >= 0 -> cIni
                    else -> -1
                }
                if (next < 0) { sb.append(linea.substring(pos)); break }
                if (next > pos) sb.append(linea.substring(pos, next))
                if (next == bIni) {
                    val bFin = linea.indexOf("**", next + 2)
                    if (bFin > next + 2) {
                        val s0 = sb.length
                        sb.append(linea.substring(next + 2, bFin))
                        sb.setSpan(StyleSpan(Typeface.BOLD), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos = bFin + 2
                    } else { sb.append("**"); pos = next + 2 }
                } else {
                    val cFin = linea.indexOf('`', next + 1)
                    if (cFin > next + 1) {
                        val s0 = sb.length
                        sb.append(linea.substring(next + 1, cFin))
                        sb.setSpan(TypefaceSpan("monospace"), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos = cFin + 1
                    } else { sb.append('`'); pos = next + 1 }
                }
            }
            if (boldLinea && sb.length > iniLinea) {
                sb.setSpan(StyleSpan(Typeface.BOLD), iniLinea, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (idx < lineas.lastIndex) sb.append('\n')
        }
        return sb
    }

    private fun burbuja(texto: String, usuario: Boolean): TextView {
        val v = TextView(this).apply {
            text = if (usuario) texto else formatearMarkdown(texto)
            textSize = 15f; setTextIsSelectable(true)
            setTextColor(Color.parseColor(if (usuario) "#FFFFFF" else "#F8FAFC"))
            background = if (usuario) fondo("#2563EB", 12f) else fondo("#1E293B", 12f, "#334155")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxWidth = (resources.displayMetrics.widthPixels * 0.86).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (usuario) Gravity.END else Gravity.START
                bottomMargin = dp(8)
            }
        }
        chat.addView(v)
        bajar()
        return v
    }

    private fun meta(texto: String) {
        if (texto.isBlank()) return
        chat.addView(TextView(this).apply {
            text = texto; textSize = 10.5f; setTextColor(Color.parseColor("#64748B"))
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
        })
        bajar()
    }

    private fun formatearMetaJson(m: JSONObject?): String {
        if (m == null) return ""
        val partes = ArrayList<String>()
        val prov = m.optString("proveedor", "")
        if (prov.isNotEmpty()) partes.add(prov)
        val her = m.optJSONArray("herramientas")
        if (her != null && her.length() > 0) {
            partes.add((0 until her.length()).joinToString(", ") { her.getString(it) })
        }
        val am = m.optJSONObject("analisis_musical")
        if (am != null) {
            val music = ArrayList<String>()
            val nota = am.optString("nota_dominante", "")
            if (nota.isNotEmpty()) music.add("$nota ${am.optDouble("frecuencia_hz", 0.0)} Hz")
            val ac = am.optString("acorde_dominante", "")
            if (ac.isNotEmpty()) music.add("acorde $ac")
            val bpm = am.optInt("bpm", 0)
            if (bpm > 0) music.add("$bpm BPM")
            val ton = am.optString("tonalidad_estimada", "")
            if (ton.isNotEmpty()) music.add(ton)
            if (music.isNotEmpty()) partes.add("DSP: " + music.joinToString(" · "))
        }
        return partes.joinToString(" · ")
    }

    private fun bajar() { scroll.post { scroll.fullScroll(View.FOCUS_DOWN) } }

    private fun conectado(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(red) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun listo(): Boolean {
        val url = SupabaseAuth.urlBase(this)
        if (url.isEmpty()) { burbuja("Falta la URL de Supabase: guárdala en la pantalla principal.", false); return false }
        if (!SupabaseAuth.tieneCredencialPara(this, "cerebro_token")) {
            tarjetaToken.visibility = View.VISIBLE
            burbuja("Inicia sesión en la pantalla principal o guarda el token del agente.", false)
            return false
        }
        if (!conectado()) {
            burbuja("Sin internet: el agente necesita conexión. La escucha y el guardado siguen funcionando sin internet y todo se sincroniza cuando vuelva.", false)
            return false
        }
        return true
    }

    private fun llamarHttp(metodo: String, funcion: String, consulta: String, cuerpo: JSONObject?): Pair<Boolean, JSONObject> {
        val base = SupabaseAuth.urlBase(this)
        var conn: HttpURLConnection? = null
        return try {
            val c = URL("$base/functions/v1/$funcion$consulta").openConnection() as HttpURLConnection
            conn = c
            conexionActiva = c
            c.requestMethod = metodo; c.connectTimeout = 15000; c.readTimeout = 150000
            if (!SupabaseAuth.aplicarAuth(this, c, "x-token", "cerebro_token")) {
                return false to JSONObject().put("error", "Falta sesión Auth o token del agente")
            }
            if (cuerpo != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val obj = try {
                if (txt.isNotBlank()) JSONObject(txt) else JSONObject()
            } catch (_: Exception) {
                JSONObject().put("error", "HTTP $code: ${txt.take(200).ifBlank { "respuesta no válida" }}")
            }
            Pair(code in 200..299, obj)
        } catch (e: Exception) {
            Pair(false, JSONObject().put("error", if (cancelado) "cancelado" else (e.message ?: "sin conexión")))
        } finally {
            if (conexionActiva === conn) conexionActiva = null
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun guardarConv(j: JSONObject) {
        val id = j.optString("conversacion_id", "")
        if (id.isNotEmpty()) prefsRef.edit().putString("conv_actual", id).apply()
    }

    private fun nuevaConversacion() {
        if (grabando || ocupado) return
        prefsRef.edit().remove("conv_actual").apply()
        chat.removeAllViews()
        saludo()
    }

    private fun mostrarChats() {
        if (!listo()) return
        Thread {
            val (ok, j) = llamarHttp("GET", "cerebro", "?conversaciones=1", null)
            uiSegura {
                val arr = j.optJSONArray("conversaciones")
                if (!ok || arr == null || arr.length() == 0) {
                    burbuja(if (ok) "Aún no hay conversaciones guardadas." else "No pude listar las conversaciones: " + j.optString("error", ""), false)
                    return@uiSegura
                }
                val ids = ArrayList<String>()
                val titulos = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    ids.add(c.getString("id"))
                    titulos.add(c.optString("actualizada_en").take(10) + " · " + c.optString("titulo"))
                }
                AlertDialog.Builder(this).setTitle("Conversaciones")
                    .setItems(titulos.toTypedArray()) { _, which -> cargarConversacion(ids[which]) }.show()
            }
        }.start()
    }

    private fun cargarConversacion(id: String) {
        if (grabando || ocupado) return
        prefsRef.edit().putString("conv_actual", id).apply()
        chat.removeAllViews()
        burbuja("Cargando conversación…", false)
        Thread {
            val (ok, j) = llamarHttp("GET", "cerebro", "?conv=$id", null)
            uiSegura {
                chat.removeAllViews()
                val arr = j.optJSONArray("mensajes")
                if (!ok || arr == null) {
                    burbuja("No pude cargar la conversación: " + j.optString("error", ""), false)
                    return@uiSegura
                }
                if (arr.length() == 0) saludo()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    val esUsuario = m.optString("rol") == "user"
                    burbuja(m.optString("contenido"), esUsuario)
                    if (!esUsuario) {
                        meta(formatearMetaJson(m.optJSONObject("meta")))
                    }
                }
            }
        }.start()
    }

    private fun enviarTexto(pregunta: String) {
        if (ocupado || grabando || pregunta.isBlank() || !listo()) return
        ocupado = true
        cancelado = false
        actualizarBotonEnviar()
        burbuja(pregunta, true); entrada.setText("")
        val b = burbuja("Pensando con calma… (los análisis amplios pueden tardar hasta un par de minutos)", false)
        val cuerpo = JSONObject().put("pregunta", pregunta)
        val conv = prefsRef.getString("conv_actual", "") ?: ""
        if (conv.isNotEmpty()) cuerpo.put("conversacion_id", conv)
        Thread {
            val (ok, j) = llamarHttp("POST", "cerebro", "", cuerpo)
            uiSegura { terminar(ok, j, b, pregunta) }
        }.start()
    }

    private fun terminar(ok: Boolean, j: JSONObject, b: TextView, pregunta: String) {
        ocupado = false
        actualizarBotonEnviar()
        if (cancelado) return
        guardarConv(j)
        val resp = if (ok) j.optString("respuesta", "").ifBlank { "(sin respuesta)" }
        else "No pude responder: " + j.optString("error", "error desconocido")
        b.text = formatearMarkdown(resp)
        if (ok && j.optString("accion") == "escuchar") {
            iniciarEscucha(j.optString("pregunta", pregunta), j.optInt("duracion_s", 20).coerceIn(5, 120))
            return
        }
        if (ok) {
            val her = j.optJSONArray("herramientas")
            val lista = if (her != null) (0 until her.length()).joinToString(", ") { her.getString(it) } else ""
            meta(j.optString("proveedor", "") + if (lista.isNotEmpty()) " · $lista" else "")
        }
    }

    private fun alternarEscucha() {
        if (grabando) { pedirParar = true; btnOir.text = "…"; return }
        iniciarEscucha(null, 0)
    }

    private fun iniciarEscucha(forzada: String?, limiteS: Int) {
        if (ocupado || grabando) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            burbuja("Concede el permiso del micrófono y vuelve a intentarlo.", false)
            return
        }
        if (!listo()) return
        val pregunta = forzada ?: entrada.text.toString().trim()
        if (forzada == null) entrada.setText("")
        if (forzada == null && pregunta.isNotEmpty()) burbuja(pregunta, true)
        grabando = true
        pedirParar = false
        cancelado = false
        val maxS = if (limiteS > 0) limiteS else 600
        val b = burbuja("🎧 Escuchando… " + (if (limiteS > 0) "(${limiteS} s)" else "pulsa ⏹ cuando quieras que analice"), false)
        btnOir.text = "⏹ 0:00"
        btnOir.contentDescription = "Detener escucha y analizar"

        val debePausar = OidoForegroundService.corriendo.get()
        if (debePausar) {
            escuchaPausadaPorAgente = true
            servicioOido(OidoForegroundService.ACTION_STOP)
        }

        Thread {
            val sr = 16000
            val trozo = sr * 30
            val ejecutor = Executors.newSingleThreadExecutor()
            val resultados = Collections.synchronizedList(ArrayList<Triple<Int, String, String>>()) // (parteIdx, texto, proveedor)
            val analisisPartes = Collections.synchronizedList(ArrayList<AnalisisMusical>())
            val errores = Collections.synchronizedList(ArrayList<String>())
            var buf = ShortArray(trozo)
            var n = 0
            var parte = 0
            var pico = 0
            var total = 0
            var ultimoSeg = -1
            val lectura = ShortArray(4096)

            fun lanzar(datos: ShortArray, largo: Int) {
                parte++
                val idx = parte
                val copia = datos.copyOf(largo)
                ejecutor.execute {
                    val analisisLocal = try { AnalizadorMusical.analizar(copia, sr) } catch (_: Throwable) { null }
                    if (analisisLocal != null) analisisPartes.add(analisisLocal)
                    val pcm = ByteArray(copia.size * 2)
                    for (i in copia.indices) {
                        val v = copia[i].toInt()
                        pcm[2 * i] = (v and 255).toByte()
                        pcm[2 * i + 1] = ((v shr 8) and 255).toByte()
                    }
                    val b64 = Base64.encodeToString(envolverWav(pcm, sr), Base64.NO_WRAP)
                    val cuerpo = JSONObject()
                        .put("audio_b64", b64)
                        .put("mime", "audio/wav")
                        .put("pregunta", pregunta)
                        .put("parte", idx)
                    if (analisisLocal != null) cuerpo.put("analisis_musical", analisisLocal.aJson())
                    val (ok, j) = llamarHttp("POST", "oidos", "", cuerpo)
                    if (ok) resultados.add(Triple(idx, j.optString("respuesta", ""), j.optString("proveedor", "oidos")))
                    else errores.add("parte $idx: ${j.optString("error", "error")}")
                }
            }

            try {
                if (debePausar) Thread.sleep(300L)
                val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.UNPROCESSED.takeIf { Build.VERSION.SDK_INT >= 24 } ?: MediaRecorder.AudioSource.MIC,
                    sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, sr * 4)
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    val fb = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, sr * 4))
                    if (fb.state != AudioRecord.STATE_INITIALIZED) { fb.release(); throw IllegalStateException("No se pudo inicializar el micrófono") }
                    fb.startRecording()
                    try {
                        while (!pedirParar && total < sr * maxS) {
                            val r = fb.read(lectura, 0, lectura.size)
                            if (r < 0) break
                            if (r == 0) continue
                            for (i in 0 until r) {
                                val s = lectura[i]
                                val a = abs(s.toInt())
                                if (a > pico) pico = a
                                buf[n++] = s
                                if (n == trozo) { lanzar(buf, n); buf = ShortArray(trozo); n = 0 }
                            }
                            total += r
                            val seg = total / sr
                            if (seg != ultimoSeg) {
                                ultimoSeg = seg
                                uiSegura { btnOir.text = String.format(Locale.US, "⏹ %d:%02d", seg / 60, seg % 60) }
                            }
                        }
                    } finally {
                        try { fb.stop() } catch (_: Throwable) {}
                        try { fb.release() } catch (_: Throwable) {}
                    }
                } else {
                    rec.startRecording()
                    try {
                        while (!pedirParar && total < sr * maxS) {
                            val r = rec.read(lectura, 0, lectura.size)
                            if (r < 0) break
                            if (r == 0) continue
                            for (i in 0 until r) {
                                val s = lectura[i]
                                val a = abs(s.toInt())
                                if (a > pico) pico = a
                                buf[n++] = s
                                if (n == trozo) { lanzar(buf, n); buf = ShortArray(trozo); n = 0 }
                            }
                            total += r
                            val seg = total / sr
                            if (seg != ultimoSeg) {
                                ultimoSeg = seg
                                uiSegura { btnOir.text = String.format(Locale.US, "⏹ %d:%02d", seg / 60, seg % 60) }
                            }
                        }
                    } finally {
                        try { rec.stop() } catch (_: Throwable) {}
                        try { rec.release() } catch (_: Throwable) {}
                    }
                }
            } catch (e: Exception) {
                ejecutor.shutdownNow()
                uiSegura {
                    grabando = false; btnOir.text = "🎧"; btnOir.contentDescription = "Escuchar audio ahora con analizador musical"
                    b.text = "No pude usar el micrófono: ${e.message}"
                }
                return@Thread
            } finally {
                if (debePausar && !destruida.get()) restaurarEscuchaContinua()
            }

            if (n > sr) lanzar(buf, n) else if (parte == 0 && n > 0) lanzar(buf, n)

            val segundos = total / sr
            uiSegura {
                grabando = false; ocupado = true
                btnOir.text = "🎧"; btnOir.contentDescription = "Escuchar audio ahora con analizador musical"
                actualizarBotonEnviar()
                b.text = "Analizando lo que escuché ($segundos s)…"
            }
            if (pico < 250) {
                ejecutor.shutdownNow()
                uiSegura {
                    ocupado = false; actualizarBotonEnviar()
                    b.text = "Casi no capté sonido. Verifica el volumen o que otra app no esté usando el micrófono."
                }
                return@Thread
            }
            ejecutor.shutdown()
            ejecutor.awaitTermination(5, TimeUnit.MINUTES)

            val ordenadas = ArrayList(resultados).sortedBy { it.first }
            val analisisGlobal = try { AnalizadorMusical.combinar(ArrayList(analisisPartes)) } catch (_: Throwable) { null }
            val analisisJson = analisisGlobal?.aJson()
            var proveedorUsado = ordenadas.firstOrNull()?.third ?: "oidos"

            val finalTxt: String = if (ordenadas.isEmpty()) {
                "No pude analizar el audio: " + (if (errores.isEmpty()) "sin respuesta" else errores[0])
            } else if (ordenadas.size == 1 && errores.isEmpty()) {
                ordenadas[0].second
            } else {
                val arrPartes = JSONArray()
                for (pIdx in 1..parte) {
                    val found = ordenadas.firstOrNull { it.first == pIdx }
                    arrPartes.put(found?.second ?: "(sin datos: esta parte falló al analizarse)")
                }
                val cuerpo = JSONObject().put("sintetizar", true).put("partes", arrPartes).put("pregunta", pregunta)
                if (analisisJson != null) cuerpo.put("analisis_musical", analisisJson)
                val (ok, j) = llamarHttp("POST", "oidos", "", cuerpo)
                if (ok) {
                    proveedorUsado = j.optString("proveedor", proveedorUsado)
                    j.optString("respuesta", "")
                } else ordenadas.joinToString("\n\n") { "Parte ${it.first}: ${it.second}" }
            }

            val etiqueta = "🎧 Escucha de " + (if (segundos >= 60) "${segundos / 60} min ${segundos % 60} s" else "$segundos s") + (if (pregunta.isNotEmpty()) ": $pregunta" else "")
            if (ordenadas.isNotEmpty() && !cancelado) {
                val g = JSONObject().put("guardar", true).put("pregunta", etiqueta).put("respuesta", finalTxt)
                if (analisisJson != null) g.put("analisis_musical", analisisJson)
                val conv = prefsRef.getString("conv_actual", "") ?: ""
                if (conv.isNotEmpty()) g.put("conversacion_id", conv)
                val (_, jg) = llamarHttp("POST", "cerebro", "", g)
                guardarConv(jg)
            }
            uiSegura {
                ocupado = false
                actualizarBotonEnviar()
                b.text = formatearMarkdown(finalTxt)
                val partesMeta = ArrayList<String>()
                partesMeta.add("$proveedorUsado · ${ordenadas.size}/$parte parte(s)")
                if (errores.isNotEmpty()) partesMeta.add("${errores.size} con error")
                if (analisisGlobal != null) partesMeta.add("DSP: ${analisisGlobal.resumenCorto()}")
                meta(partesMeta.joinToString(" · "))
            }
        }.start()
    }

    private fun envolverWav(pcm: ByteArray, sr: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val len = pcm.size
        fun i32(v: Int) { out.write(v and 255); out.write((v shr 8) and 255); out.write((v shr 16) and 255); out.write((v shr 24) and 255) }
        fun i16(v: Int) { out.write(v and 255); out.write((v shr 8) and 255) }
        out.write("RIFF".toByteArray()); i32(36 + len)
        out.write("WAVE".toByteArray()); out.write("fmt ".toByteArray())
        i32(16); i16(1); i16(1); i32(sr); i32(sr * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(len); out.write(pcm)
        return out.toByteArray()
    }
}
