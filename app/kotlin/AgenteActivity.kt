package com.k2fsa.sherpa.onnx

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import kotlin.math.abs

class AgenteActivity : Activity() {

    private val prefsRef: SharedPreferences by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private lateinit var scroll: ScrollView
    private lateinit var chat: LinearLayout
    private lateinit var entrada: EditText
    private lateinit var tarjetaToken: LinearLayout
    private val historial = JSONArray()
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
            addView(TextView(context).apply { text = "Oye, recuerda y razona"; textSize = 12f; setTextColor(Color.parseColor("#22D3EE")) })
        }
        val btnToken = Button(this).apply {
            text = "Token"; textSize = 11f; setTextColor(Color.parseColor("#E2E8F0")); background = fondo("#1E293B", 8f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            setOnClickListener { tarjetaToken.visibility = if (tarjetaToken.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }
        val btnCerrar = Button(this).apply {
            text = "Cerrar"; textSize = 11f; setTextColor(Color.parseColor("#FCA5A5")); background = fondo("#1E293B", 8f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { finish() }
        }
        cabecera.addView(titulos); cabecera.addView(btnToken); cabecera.addView(btnCerrar)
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
        chips.addView(boton("Mi día", "#1E293B", 1f, true) { enviarTexto("Resume lo que pasó hoy en mi día: temas, personas, emociones y cosas importantes.") })
        chips.addView(boton("Ahora", "#1E293B", 1f, true) { enviarTexto("¿Qué estás escuchando ahora mismo y cómo se siente el ambiente?") })
        chips.addView(boton("Sonidos", "#1E293B", 1f, false) { enviarTexto("¿Qué sonidos no verbales se detectaron hoy y cuándo?") })
        root.addView(chips)

        val filaEntrada = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        entrada = EditText(this).apply {
            hint = "Pregunta, o escribe qué analizar y pulsa 🎧"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4; textSize = 14f; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
            background = fondo("#111827", 12f, "#334155"); setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        filaEntrada.addView(entrada)
        filaEntrada.addView(botonChico("🎧", "#7C3AED") { escuchar(null) })
        filaEntrada.addView(botonChico("Enviar", "#0EA5E9") { enviarTexto(entrada.text.toString().trim()) })
        root.addView(filaEntrada)

        setContentView(root)
        burbuja("Soy tu agente. Pregúntame por lo que escuchaste hoy (incluye emociones estimadas desde el texto), o por lo que pasa ahora mismo: en ese caso escucho 15 segundos como lo haría una persona. También puedes pulsar 🎧 tú mismo; si escribes algo antes, lo uso como pregunta.", false)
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

    private fun listo(): Boolean {
        val url = prefsRef.getString("supabase_url", "")?.trim() ?: ""
        val token = prefsRef.getString("cerebro_token", "")?.trim() ?: ""
        if (url.isEmpty()) { burbuja("Falta la URL de Supabase: guárdala en la pantalla principal.", false); return false }
        if (token.isEmpty()) { tarjetaToken.visibility = View.VISIBLE; burbuja("Falta el token del agente: pégalo arriba y guárdalo.", false); return false }
        return true
    }

    private fun enviarTexto(pregunta: String) {
        if (ocupado || pregunta.isBlank() || !listo()) return
        ocupado = true
        burbuja(pregunta, true); entrada.setText("")
        val b = burbuja("Pensando…", false)
        val cuerpo = JSONObject().put("pregunta", pregunta).put("historial", JSONArray(historial.toString()))
        consultar("cerebro", cuerpo, b, pregunta)
    }

    private fun consultar(funcion: String, cuerpo: JSONObject, b: TextView, pregunta: String) {
        val base = (prefsRef.getString("supabase_url", "") ?: "").trim().trimEnd('/')
        val token = (prefsRef.getString("cerebro_token", "") ?: "").trim()
        Thread {
            var ok = false
            var j = JSONObject()
            try {
                val c = URL("$base/functions/v1/$funcion").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 15000; c.readTimeout = 120000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setRequestProperty("x-token", token)
                c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                ok = code in 200..299
                j = JSONObject(txt)
            } catch (e: Exception) {
                ok = false
                j = JSONObject().put("error", e.message ?: "sin conexión")
            }
            val okFinal = ok
            val jFinal = j
            runOnUiThread { terminar(okFinal, jFinal, b, pregunta) }
        }.start()
    }

    private fun terminar(ok: Boolean, j: JSONObject, b: TextView, pregunta: String) {
        ocupado = false
        val resp = if (ok) j.optString("respuesta", "").ifBlank { "(sin respuesta)" }
        else "No pude responder: " + j.optString("error", "error desconocido")
        b.text = limpiar(resp)
        if (ok && j.optString("accion") == "escuchar") {
            escuchar(j.optString("pregunta", pregunta))
            return
        }
        if (ok) {
            historial.put(JSONObject().put("role", "user").put("content", pregunta))
            historial.put(JSONObject().put("role", "assistant").put("content", resp.take(1200)))
            while (historial.length() > 10) historial.remove(0)
            val her = j.optJSONArray("herramientas")
            val lista = if (her != null) (0 until her.length()).joinToString(", ") { her.getString(it) } else ""
            meta(j.optString("proveedor", "") + if (lista.isNotEmpty()) " · $lista" else "")
        }
    }

    private fun escuchar(forzada: String?) {
        if (ocupado) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            burbuja("Concede el permiso del micrófono y vuelve a intentarlo.", false)
            return
        }
        if (!listo()) return
        val pregunta = forzada ?: entrada.text.toString().trim()
        if (forzada == null) entrada.setText("")
        ocupado = true
        if (forzada == null && pregunta.isNotEmpty()) burbuja(pregunta, true)
        val b = burbuja("🎧 Escuchando 15 s… habla, canta, silba o deja que suene lo que quieras analizar.", false)
        Thread {
            val sr = 16000
            val total = sr * 15
            val shorts = ShortArray(total)
            var pico = 0
            try {
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, sr * 4)
                rec.startRecording()
                var n = 0
                while (n < total) {
                    val r = rec.read(shorts, n, minOf(4096, total - n))
                    if (r > 0) n += r else if (r < 0) break
                }
                rec.stop(); rec.release()
                for (s in shorts) pico = maxOf(pico, abs(s.toInt()))
            } catch (e: Exception) {
                runOnUiThread { ocupado = false; b.text = "No pude usar el micrófono: ${e.message}" }
                return@Thread
            }
            if (pico < 250) {
                runOnUiThread {
                    ocupado = false
                    b.text = "Casi no capté sonido. Si la escucha en segundo plano tiene ocupado el micrófono, deténla y prueba otra vez."
                }
                return@Thread
            }
            val pcm = ByteArray(total * 2)
            for (i in 0 until total) {
                val v = shorts[i].toInt()
                pcm[2 * i] = (v and 255).toByte()
                pcm[2 * i + 1] = ((v shr 8) and 255).toByte()
            }
            val b64 = Base64.encodeToString(envolverWav(pcm, sr), Base64.NO_WRAP)
            val cuerpo = JSONObject().put("audio_b64", b64).put("mime", "audio/wav").put("pregunta", pregunta)
            runOnUiThread {
                b.text = "Analizando lo que escuché…"
                consultar("oidos", cuerpo, b, "(audio) " + pregunta)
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
