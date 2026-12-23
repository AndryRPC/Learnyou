package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

class Ajuste(
    val clave: String, val grupo: String, val titulo: String, val detalle: String,
    val min: Float, val max: Float, val paso: Float, val defecto: Float,
    val unidad: String = "", val decimales: Int = 2, val reinicio: Boolean = false, val interruptor: Boolean = false
)

object Ajustes {
    const val PREFS = "oido_prefs"

    val ITEMS: List<Ajuste> = listOf(
        Ajuste("agc_activo", "Audio y AGC", "AGC activado", "Sube y baja la ganancia segun el ruido. Apagalo para comparar.", 0f, 1f, 1f, 1f, interruptor = true),
        Ajuste("agc_max", "Audio y AGC", "Ganancia maxima del AGC", "Techo de amplificacion. Mas alto ayuda con voces lejanas pero amplifica ruido.", 1f, 15f, 0.5f, 9.5f, "x", 1),
        Ajuste("agc_objetivo", "Audio y AGC", "Nivel objetivo de voz", "Volumen (RMS) al que el AGC intenta llevar la voz.", 0.03f, 0.15f, 0.005f, 0.075f, "", 3),
        Ajuste("compuerta_min", "Audio y AGC", "Compuerta minima de energia", "Turnos con menos energia que esto se descartan como ruido.", 0.002f, 0.02f, 0.0005f, 0.0065f, "", 4),
        Ajuste("vad_umbral", "Deteccion de voz (VAD)", "Sensibilidad del VAD", "Mas bajo detecta voz mas facil; mas alto exige voz clara.", 0.2f, 0.9f, 0.05f, 0.50f, "", 2, reinicio = true),
        Ajuste("vad_silencio_s", "Deteccion de voz (VAD)", "Silencio para cerrar una frase", "Cuanto silencio espera antes de terminar la frase.", 0.3f, 2.5f, 0.1f, 1.1f, "s", 1, reinicio = true),
        Ajuste("vad_min_habla_s", "Deteccion de voz (VAD)", "Habla minima", "Voces mas cortas que esto no cuentan.", 0.10f, 1.0f, 0.05f, 0.35f, "s", 2, reinicio = true),
        Ajuste("pre_roll_ms", "Deteccion de voz (VAD)", "Audio previo a la frase", "Margen antes de la voz para no comerse el inicio.", 0f, 800f, 50f, 350f, "ms", 0),
        Ajuste("post_roll_ms", "Deteccion de voz (VAD)", "Audio posterior a la frase", "Silencio que se deja al final de cada turno.", 100f, 1000f, 50f, 300f, "ms", 0),
        Ajuste("dur_min_s", "Deteccion de voz (VAD)", "Duracion minima del turno", "Turnos mas cortos se descartan antes de transcribir.", 0.2f, 1.0f, 0.05f, 0.40f, "s", 2),
        Ajuste("seg_max_s", "Deteccion de voz (VAD)", "Duracion maxima del turno", "Corta turnos largos para no acumular errores ni retrasar la transcripcion. Mas bajo = frases mas cortas.", 8f, 28f, 1f, 15f, "s", 0),
        Ajuste("umbral_voz", "Hablantes", "Umbral para reconocer tu voz", "Similitud minima con tu huella. Solo aplica si grabaste tu huella.", 0.20f, 0.80f, 0.01f, 0.48f, "", 2),
        Ajuste("umbral_persona", "Hablantes", "Umbral entre personas distintas", "Similitud minima para considerar la misma persona.", 0.30f, 0.80f, 0.01f, 0.50f, "", 2),
        Ajuste("min_emb_ms", "Hablantes", "Duracion minima para identificar voz", "Turnos mas cortos reutilizan el hablante anterior. Con audio corto la identificacion se equivoca mas.", 800f, 3000f, 100f, 2000f, "ms", 0),
        Ajuste("dividir_voces", "Hablantes", "Separar dos voces en un turno largo", "Parte el turno cuando cambia la voz. Apagado por defecto: cortaba frases a la mitad.", 0f, 1f, 1f, 0f, interruptor = true),
        Ajuste("split_umbral", "Hablantes", "Sensibilidad para separar voces", "Mas bajo = corta menos. Mas alto = corta con cualquier cambio.", 0.10f, 0.80f, 0.05f, 0.40f, "", 2),
        Ajuste("tag_prob_espec", "Sonidos del entorno", "Confianza minima (sonido especifico)", "Para sonidos como Car, Door, Dog.", 0.15f, 0.70f, 0.05f, 0.30f, "", 2),
        Ajuste("tag_prob_gen", "Sonidos del entorno", "Confianza minima (categoria general)", "Para Vehicle o Animal si no hay nada mas especifico.", 0.30f, 0.90f, 0.05f, 0.45f, "", 2),
        Ajuste("tag_cooldown_s", "Sonidos del entorno", "Pausa entre repeticiones", "No repite el mismo sonido antes de este tiempo.", 5f, 60f, 5f, 15f, "s", 0),
        Ajuste("tag_ventana_s", "Sonidos del entorno", "Ventana de analisis", "Segundos de audio analizados cada vez.", 1f, 5f, 1f, 2f, "s", 0),
        Ajuste("asr_hilos", "Transcripcion", "Hilos de CPU del reconocedor", "4 aprovecha los nucleos rapidos (Helio G36); mas hilos gastan mas bateria.", 1f, 4f, 1f, 4f, "", 0, reinicio = true),
        Ajuste("diagnostico", "Diagnostico", "Guardar audio y metricas de cada turno", "Guarda WAV + CSV para revisar que escucho el modelo.", 0f, 1f, 1f, 0f, interruptor = true)
    )

    private fun buscar(clave: String): Ajuste = ITEMS.first { it.clave == clave }
    fun valor(prefs: SharedPreferences, clave: String): Float = prefs.getFloat(clave, buscar(clave).defecto)
    fun activo(prefs: SharedPreferences, clave: String): Boolean = prefs.getBoolean(clave, buscar(clave).defecto > 0.5f)

    fun formato(a: Ajuste, v: Float): String {
        val num = String.format(Locale.US, "%." + a.decimales + "f", v)
        return if (a.unidad.isEmpty()) num else num + " " + a.unidad
    }

    fun construirConfig(p: SharedPreferences): PipelineConfig = PipelineConfig(
        preRollMs = valor(p, "pre_roll_ms").roundToInt(),
        postRollMs = valor(p, "post_roll_ms").roundToInt(),
        useAgc = activo(p, "agc_activo"),
        diagnosticMode = activo(p, "diagnostico"),
        agcMax = valor(p, "agc_max"),
        agcObjetivo = valor(p, "agc_objetivo"),
        compuertaMin = valor(p, "compuerta_min"),
        durMinSegSec = valor(p, "dur_min_s"),
        maxSegmentSec = valor(p, "seg_max_s").roundToInt(),
        minSpeakerEmbeddingMs = valor(p, "min_emb_ms").roundToInt(),
        splitSpeakers = activo(p, "dividir_voces"),
        speakerChangeThreshold = valor(p, "split_umbral"),
        umbralVoz = valor(p, "umbral_voz"),
        umbralPersona = valor(p, "umbral_persona"),
        tagProbEspecifica = valor(p, "tag_prob_espec"),
        tagProbGenerica = valor(p, "tag_prob_gen"),
        tagCooldownMs = (valor(p, "tag_cooldown_s") * 1000f).toLong(),
        tagVentanaSeg = valor(p, "tag_ventana_s").roundToInt()
    )

    fun restablecer(prefs: SharedPreferences) {
        val ed = prefs.edit()
        for (a in ITEMS) ed.remove(a.clave)
        ed.apply()
    }
}

class AjustesActivity : Activity() {
    private val prefs: SharedPreferences by lazy { getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE) }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun fondo(color: String, r: Float) = GradientDrawable().apply {
        setColor(Color.parseColor(color)); cornerRadius = r * resources.displayMetrics.density
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(UiTema.BG))
            fitsSystemWindows = true
        }
        val raiz = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(18), dp(14), dp(24)) }
        scroll.addView(raiz)
        raiz.addView(TextView(this).apply {
            text = "Ajustes"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#F8FAFC"))
        })
        raiz.addView(TextView(this).apply {
            text = "Los cambios se aplican al instante, salvo los marcados con (reiniciar escucha)."
            textSize = 12.5f; setTextColor(Color.parseColor("#94A3B8")); setPadding(0, dp(4), 0, dp(10))
        })
        var grupo = ""
        for (a in Ajustes.ITEMS) {
            if (a.grupo != grupo) {
                grupo = a.grupo
                raiz.addView(TextView(this).apply {
                    text = a.grupo.uppercase(Locale.ROOT); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#38BDF8")); setPadding(0, dp(16), 0, dp(6))
                })
            }
            raiz.addView(crearFila(a))
        }
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(20), 0, 0) }
        fila.addView(Button(this).apply {
            text = "Restablecer todo"; textSize = 12f; setTextColor(Color.WHITE); background = fondo("#B45309", 8f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            setOnClickListener {
                AlertDialog.Builder(this@AjustesActivity)
                    .setTitle("Restablecer ajustes")
                    .setMessage("¿Volver todos los ajustes a sus valores por defecto?")
                    .setPositiveButton("Restablecer") { _, _ -> Ajustes.restablecer(prefs); recreate() }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        })
        fila.addView(Button(this).apply {
            text = "Volver"; textSize = 12f; setTextColor(Color.WHITE); background = fondo("#475569", 8f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { finish() }
        })
        raiz.addView(fila)
        setContentView(scroll)
    }

    private fun crearFila(a: Ajuste): LinearLayout {
        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = fondo("#111827", 10f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val sufijo = if (a.reinicio) "  (reiniciar escucha)" else ""
        if (a.interruptor) {
            caja.addView(Switch(this).apply {
                text = a.titulo + sufijo; textSize = 14f; setTextColor(Color.parseColor("#F8FAFC"))
                isChecked = Ajustes.activo(prefs, a.clave)
                setOnCheckedChangeListener { _, m -> prefs.edit().putBoolean(a.clave, m).apply() }
            })
            caja.addView(TextView(this).apply {
                text = a.detalle; textSize = 12f; setTextColor(Color.parseColor("#94A3B8")); setPadding(0, dp(4), 0, 0)
            })
            return caja
        }
        val cab = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cab.addView(TextView(this).apply {
            text = a.titulo + sufijo; textSize = 14f; setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valorTxt = TextView(this).apply {
            textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#34D399"))
            text = Ajustes.formato(a, Ajustes.valor(prefs, a.clave))
        }
        cab.addView(valorTxt)
        caja.addView(cab)
        caja.addView(TextView(this).apply {
            text = a.detalle + " (defecto: " + Ajustes.formato(a, a.defecto) + ")"
            textSize = 12f; setTextColor(Color.parseColor("#94A3B8")); setPadding(0, dp(2), 0, dp(4))
        })
        val pasos = ((a.max - a.min) / a.paso).roundToInt()
        val barra = SeekBar(this)
        barra.max = pasos
        barra.progress = ((Ajustes.valor(prefs, a.clave) - a.min) / a.paso).roundToInt().coerceIn(0, pasos)
        barra.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val crudo = a.min + progress * a.paso
                val escala = Math.pow(10.0, a.decimales.toDouble())
                val v = ((crudo * escala).roundToInt() / escala).toFloat().coerceIn(a.min, a.max)
                valorTxt.text = Ajustes.formato(a, v)
                if (fromUser) prefs.edit().putFloat(a.clave, v).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        caja.addView(barra)
        return caja
    }
}
