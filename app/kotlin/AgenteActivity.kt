package com.k2fsa.sherpa.onnx

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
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
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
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
import kotlin.math.abs

class AgenteActivity : Activity() {

    private val prefsRef: SharedPreferences by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private lateinit var scroll: ScrollView
    private lateinit var chat: LinearLayout
    private lateinit var entrada: EditText
    private lateinit var tarjetaToken: LinearLayout
    private lateinit var btnOir: Button
    @Volatile private var grabando = false
    @Volatile private var pedirParar = false
    private var ocupado = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fondo(hex: String, radio: Float, borde: String? = null) = GradientDrawable().apply {
        setColor(Color.parseColor(hex)); cornerRadius = radio * resources.displayMetrics.density
        if (borde != null) setStroke(dp(1), Color.parseColor(borde))
    }

    private fun boton(t: String, color: String, peso: Float, margenDer: Boolean, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 12f; setTextColor(Color.WHITE); background = fondo(color, 8f)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, peso).apply { if (margenDer) rightMargin = dp(6) }
        setOnClickListener { accion() }
    }

    private fun botonChico(t: String, color: String, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 14f; setTextColor(Color.WHITE); background = fondo(color, 10f)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) }
        setOnClickListener { accion() }
    }

    private fun botonCabecera(t: String, colorTexto: String, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 10.5f; setTextColor(Color.parseColor(colorTexto)); background = fondo("#1E293B", 8f)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) }
        setOnClickListener { accion() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(14), dp(18), dp(14), dp(12))
        }

        val cabecera = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(8)) }
        val titulos = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply { text = "Agente"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC")) })
            addView(TextView(context).apply { text = "Requiere internet"; textSize = 12f; setTextColor(Color.parseColor("#22D3EE")) })
        }
        cabecera.addView(titulos)
        cabecera.addView(botonCabecera("Chats", "#E2E8F0") { mostrarChats() })
        cabecera.addView(botonCabecera("Nueva", "#E2E8F0") { nuevaConversacion() })
        cabecera.addView(botonCabecera("Token", "#E2E8F0") { tarjetaToken.visibility = if (tarjetaToken.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        cabecera.addView(botonCabecera("✕", "#FCA5A5") { finish() })
        root.addView(cabecera)

        val tokenGuardado = prefsRef.getString("cerebro_token", "") ?: ""
        tarjetaToken = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = fondo("#111827", 12f, "#1F2937")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = if (tokenGuardado.isEmpty()) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val inputToken = EditText(this).apply {
            hint = "Token del agente (LEARNYOU_TOKEN)"; setText(tokenGuardado)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val filaToken = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filaToken.addView(boton("Guardar token", "#2563EB", 1f, false) {
            prefsRef.edit().putString("cerebro_token", inputToken.text.toString().trim()).apply()
            tarjetaToken.visibility = View.GONE
            burbuja("Token guardado.", false)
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
        chips.addView(boton("Análisis de hoy", "#1E293B", 1.3f, true) { enviarTexto("Haz un análisis amplio y profundo de mi día de hoy: panorama, momentos clave, emociones, pendientes y observaciones. Si hoy no hay datos, analiza el último día con datos.") })
        chips.addView(boton("Importante", "#1E293B", 1f, true) { enviarTexto("¿Qué fue lo más importante que se dijo en los últimos días y qué tareas o compromisos quedaron pendientes?") })
        chips.addView(boton("Sonidos", "#1E293B", 1f, false) { enviarTexto("¿Qué sonidos no verbales se detectaron en el último día con datos y cuándo?") })
        root.addView(chips)

        val filaEntrada = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        entrada = EditText(this).apply {
            hint = "Pregunta, o pulsa 🎧 para que escuche"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4; textSize = 14f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
            background = fondo("#111827", 12f, "#334155"); setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        filaEntrada.addView(entrada)
        btnOir = botonChico("🎧", "#7C3AED") { alternarEscucha() }
        filaEntrada.addView(btnOir)
        filaEntrada.addView(botonChico("Enviar", "#0EA5E9") { enviarTexto(entrada.text.toString().trim()) })
        root.addView(filaEntrada)

        setContentView(root)
        val conv = prefsRef.getString("conv_actual", "") ?: ""
        if (conv.isNotEmpty() && tokenGuardado.isNotEmpty() && conectado()) cargarConversacion(conv) else saludo()
    }

    private fun saludo() {
        burbuja("Soy tu agente y funciono con internet. Tus conversaciones conmigo se guardan: toca Chats para volver a una anterior. Puedo analizar tu día, buscar en la web y escuchar: pulsa 🎧 para empezar a escuchar el tiempo que necesites y vuelve a pulsarlo (⏹) para que analice todo lo que oyó. Si escribes algo antes, lo uso como pregunta.", false)
    }

    private fun limpiar(t: String): String =
        t.replace("**", "").replace(Regex("(?m)^\\s*[*-] "), "• ").trim()

    private fun burbuja(texto: String, usuario: Boolean): TextView {
        val v = TextView(this).apply {
            text = texto; textSize = 15f; setTextIsSelectable(true)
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
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
        })
        bajar()
    }

    private fun bajar() { scroll.post { scroll.fullScroll(View.FOCUS_DOWN) } }

    private fun conectado(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(red) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun listo(): Boolean {
        val url = prefsRef.getString("supabase_url", "")?.trim() ?: ""
        val token = prefsRef.getString("cerebro_token", "")?.trim() ?: ""
        if (url.isEmpty()) { burbuja("Falta la URL de Supabase: guárdala en la pantalla principal.", false); return false }
        if (token.isEmpty()) { tarjetaToken.visibility = View.VISIBLE; burbuja("Falta el token del agente: pégalo arriba y guárdalo.", false); return false }
        if (!conectado()) {
            burbuja("Sin internet: el agente necesita conexión. La escucha y el guardado siguen funcionando sin internet y todo se sincroniza cuando vuelva.", false)
            return false
        }
        return true
    }

    private fun llamarHttp(metodo: String, funcion: String, consulta: String, cuerpo: JSONObject?): Pair<Boolean, JSONObject> {
        val base = (prefsRef.getString("supabase_url", "") ?: "").trim().trimEnd('/')
        val token = (prefsRef.getString("cerebro_token", "") ?: "").trim()
        return try {
            val c = URL("$base/functions/v1/$funcion$consulta").openConnection() as HttpURLConnection
            c.requestMethod = metodo; c.connectTimeout = 15000; c.readTimeout = 150000
            c.setRequestProperty("x-token", token)
            if (cuerpo != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            Pair(code in 200..299, JSONObject(txt))
        } catch (e: Exception) {
            Pair(false, JSONObject().put("error", e.message ?: "sin conexión"))
        }
    }

    private fun guardarConv(j: JSONObject) {
        val id = j.optString("conversacion_id", "")
        if (id.isNotEmpty()) prefsRef.edit().putString("conv_actual", id).apply()
    }

    private fun nuevaConversacion() {
        if (grabando) return
        prefsRef.edit().remove("conv_actual").apply()
        chat.removeAllViews()
        saludo()
    }

    private fun mostrarChats() {
        if (!listo()) return
        Thread {
            val (ok, j) = llamarHttp("GET", "cerebro", "?conversaciones=1", null)
            runOnUiThread {
                val arr = j.optJSONArray("conversaciones")
                if (!ok || arr == null || arr.length() == 0) {
                    burbuja(if (ok) "Aún no hay conversaciones guardadas." else "No pude listar las conversaciones: " + j.optString("error", ""), false)
                    return@runOnUiThread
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
        if (grabando) return
        prefsRef.edit().putString("conv_actual", id).apply()
        chat.removeAllViews()
        burbuja("Cargando conversación…", false)
        Thread {
            val (ok, j) = llamarHttp("GET", "cerebro", "?conv=$id", null)
            runOnUiThread {
                chat.removeAllViews()
                val arr = j.optJSONArray("mensajes")
                if (!ok || arr == null) {
                    burbuja("No pude cargar la conversación: " + j.optString("error", ""), false)
                    return@runOnUiThread
                }
                if (arr.length() == 0) saludo()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    burbuja(limpiar(m.optString("contenido")), m.optString("rol") == "user")
                }
            }
        }.start()
    }

    private fun enviarTexto(pregunta: String) {
        if (ocupado || grabando || pregunta.isBlank() || !listo()) return
        ocupado = true
        burbuja(pregunta, true); entrada.setText("")
        val b = burbuja("Pensando con calma… (los análisis amplios pueden tardar hasta un par de minutos)", false)
        val cuerpo = JSONObject().put("pregunta", pregunta)
        val conv = prefsRef.getString("conv_actual", "") ?: ""
        if (conv.isNotEmpty()) cuerpo.put("conversacion_id", conv)
        Thread {
            val (ok, j) = llamarHttp("POST", "cerebro", "", cuerpo)
            runOnUiThread { terminar(ok, j, b, pregunta) }
        }.start()
    }

    private fun terminar(ok: Boolean, j: JSONObject, b: TextView, pregunta: String) {
        ocupado = false
        guardarConv(j)
        val resp = if (ok) j.optString("respuesta", "").ifBlank { "(sin respuesta)" }
        else "No pude responder: " + j.optString("error", "error desconocido")
        b.text = limpiar(resp)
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
        if (grabando) { pedirParar = true; btnOir.text = "Analizando…"; return }
        iniciarEscucha(null, 0)
    }

    // limiteS = 0: escucha hasta que pulses ⏹ (máximo 10 minutos). Si no, se detiene sola a los limiteS segundos.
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
        val maxS = if (limiteS > 0) limiteS else 600
        val b = burbuja("🎧 Escuchando… " + (if (limiteS > 0) "(${limiteS} s)" else "pulsa ⏹ cuando quieras que analice"), false)
        btnOir.text = "⏹ 0:00"
        Thread {
            val sr = 16000
            val trozo = sr * 30
            val ejecutor = Executors.newSingleThreadExecutor()
            val resultados = Collections.synchronizedList(ArrayList<String>())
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
                    val pcm = ByteArray(copia.size * 2)
                    for (i in copia.indices) {
                        val v = copia[i].toInt()
                        pcm[2 * i] = (v and 255).toByte()
                        pcm[2 * i + 1] = ((v shr 8) and 255).toByte()
                    }
                    val b64 = Base64.encodeToString(envolverWav(pcm, sr), Base64.NO_WRAP)
                    val cuerpo = JSONObject().put("audio_b64", b64).put("mime", "audio/wav").put("pregunta", pregunta).put("parte", idx)
                    val (ok, j) = llamarHttp("POST", "oidos", "", cuerpo)
                    if (ok) resultados.add(j.optString("respuesta", "")) else errores.add(j.optString("error", "error"))
                }
            }

            try {
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, sr * 4)
                rec.startRecording()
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
                        runOnUiThread { btnOir.text = String.format(Locale.US, "⏹ %d:%02d", seg / 60, seg % 60) }
                    }
                }
                rec.stop(); rec.release()
            } catch (e: Exception) {
                ejecutor.shutdownNow()
                runOnUiThread { grabando = false; btnOir.text = "🎧"; b.text = "No pude usar el micrófono: ${e.message}" }
                return@Thread
            }
            if (n > sr) lanzar(buf, n) else if (parte == 0 && n > 0) lanzar(buf, n)

            val segundos = total / sr
            runOnUiThread {
                grabando = false; ocupado = true; btnOir.text = "🎧"
                b.text = "Analizando lo que escuché ($segundos s)…"
            }
            if (pico < 250) {
                ejecutor.shutdownNow()
                runOnUiThread { ocupado = false; b.text = "Casi no capté sonido. Si la escucha en segundo plano tiene ocupado el micrófono, deténla y prueba otra vez." }
                return@Thread
            }
            ejecutor.shutdown()
            ejecutor.awaitTermination(5, TimeUnit.MINUTES)

            var finalTxt = ""
            if (resultados.isEmpty()) {
                finalTxt = "No pude analizar el audio: " + (if (errores.isEmpty()) "sin respuesta" else errores[0])
            } else if (resultados.size == 1) {
                finalTxt = resultados[0]
            } else {
                val cuerpo = JSONObject().put("sintetizar", true).put("partes", JSONArray(ArrayList(resultados))).put("pregunta", pregunta)
                val (ok, j) = llamarHttp("POST", "oidos", "", cuerpo)
                finalTxt = if (ok) j.optString("respuesta", "") else resultados.joinToString("\n\n")
            }
            val etiqueta = "🎧 Escucha de " + (if (segundos >= 60) "${segundos / 60} min ${segundos % 60} s" else "$segundos s") + (if (pregunta.isNotEmpty()) ": $pregunta" else "")
            if (resultados.isNotEmpty()) {
                val g = JSONObject().put("guardar", true).put("pregunta", etiqueta).put("respuesta", finalTxt)
                val conv = prefsRef.getString("conv_actual", "") ?: ""
                if (conv.isNotEmpty()) g.put("conversacion_id", conv)
                val (_, jg) = llamarHttp("POST", "cerebro", "", g)
                guardarConv(jg)
            }
            runOnUiThread {
                ocupado = false
                b.text = limpiar(finalTxt)
                meta(if (errores.isEmpty()) "gemini · ${resultados.size} parte(s)" else "gemini · ${resultados.size} parte(s) · ${errores.size} con error")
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
