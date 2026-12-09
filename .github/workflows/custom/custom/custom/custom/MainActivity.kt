package com.k2fsa.sherpa.onnx

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.DataOutputStream
import java.io.File

class MainActivity : Activity() {

        private lateinit var statusText: TextView

            override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)

                                val prefs = getSharedPreferences("oido_prefs", Context.MODE_PRIVATE)
                                        val root = ScrollView(this)
                                                val layout = LinearLayout(this).apply {
                                                                orientation = LinearLayout.VERTICAL
                                                                            setPadding(48, 64, 48, 64)
                                                }

                                                        val titulo = TextView(this).apply {
                                                                        text = "Oido Memoria (HONOR X6a)"
                                                                                    textSize = 22f
                                                        }

                                                                val inputUrl = EditText(this).apply {
                                                                                hint = "URL Supabase (https://xxxx.supabase.co)"
                                                                                            setText(prefs.getString("supabase_url", ""))
                                                                }

                                                                        val inputClave = EditText(this).apply {
                                                                                        hint = "Valor de tu secreto Clave"
                                                                                                    setText(prefs.getString("clave", ""))
                                                                        }

                                                                                val btnGuardar = Button(this).apply {
                                                                                                text = "1. Guardar configuracion"
                                                                                                            setOnClickListener {
                                                                                                                                prefs.edit()
                                                                                                                                                    .putString("supabase_url", inputUrl.text.toString().trim())
                                                                                                                                                                        .putString("clave", inputClave.text.toString().trim())
                                                                                                                                                                                            .apply()
                                                                                                                                                                                                            statusText.text = "Configuracion guardada."
                                                                                                            }
                                                                                }

                                                                                        val btnGrabarVoz = Button(this).apply {
                                                                                                        text = "2. Grabar mi voz (8 segundos)"
                                                                                                                    setOnClickListener {
                                                                                                                                        if (verificarPermisos()) grabarHuellaVocal()
                                                                                                                    }
                                                                                        }

                                                                                                val btnIniciar = Button(this).apply {
                                                                                                                text = "3. Iniciar escucha continua (pantalla apagada)"
                                                                                                                            setOnClickListener {
                                                                                                                                                if (verificarPermisos()) {
                                                                                                                                                                        val i = Intent(this@MainActivity, OidoForegroundService::class.java).apply {
                                                                                                                                                                                                    action = OidoForegroundService.ACTION_START
                                                                                                                                                                        }
                                                                                                                                                                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                                                                                                                                                                                        startForegroundService(i)
                                                                                                                                                                                            } else {
                                                                                                                                                                                                                        startService(i)
                                                                                                                                                                                            }
                                                                                                                                                                                                                statusText.text = "Servicio activo. Ya puedes bloquear la pantalla."
                                                                                                                                                }
                                                                                                                            }
                                                                                                }

                                                                                                        val btnDetener = Button(this).apply {
                                                                                                                        text = "Detener servicio"
                                                                                                                                    setOnClickListener {
                                                                                                                                                        val i = Intent(this@MainActivity, OidoForegroundService::class.java).apply {
                                                                                                                                                                                action = OidoForegroundService.ACTION_STOP
                                                                                                                                                        }
                                                                                                                                                                        startService(i)
                                                                                                                                                                                        statusText.text = "Servicio detenido."
                                                                                                                                    }
                                                                                                        }

                                                                                                                statusText = TextView(this).apply {
                                                                                                                                val tieneVoz = File(filesDir, "mi_voz.vec").exists()
                                                                                                                                            text = if (tieneVoz) "Huella vocal lista." else "Falta grabar huella vocal."
                                                                                                                                                        setPadding(0, 32, 0, 0)
                                                                                                                }

                                                                                                                        layout.addView(titulo)
                                                                                                                                layout.addView(inputUrl)
                                                                                                                                        layout.addView(inputClave)
                                                                                                                                                layout.addView(btnGuardar)
                                                                                                                                                        layout.addView(btnGrabarVoz)
                                                                                                                                                                layout.addView(btnIniciar)
                                                                                                                                                                        layout.addView(btnDetener)
                                                                                                                                                                                layout.addView(statusText)
                                                                                                                                                                                        root.addView(layout)
                                                                                                                                                                                                setContentView(root)

                                                                                                                                                                                                        verificarPermisos()
            }

                private fun verificarPermisos(): Boolean {
                            val faltantes = mutableListOf<String>()
                                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                                    faltantes.add(Manifest.permission.RECORD_AUDIO)
                                    }
                                            if (Build.VERSION.SDK_INT >= 33 &&
                                                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                                                ) {
                                                                                faltantes.add(Manifest.permission.POST_NOTIFICATIONS)
                                                                }
                                                                        if (faltantes.isNotEmpty()) {
                                                                                        requestPermissions(faltantes.toTypedArray(), 100)
                                                                                                    return false
                                                                        }
                                                                                return true
                }

                    private fun grabarHuellaVocal() {
                                statusText.text = "Habla normal durante 8 segundos..."
                                        Thread {
                                                        val sampleRate = 16000
                                                                    val totalSamples = sampleRate * 8
                                                                                val recorder = AudioRecord(
                                                                                                    MediaRecorder.AudioSource.MIC,
                                                                                                                    sampleRate,
                                                                                                                                    AudioFormat.CHANNEL_IN_MONO,
                                                                                                                                                    AudioFormat.ENCODING_PCM_16BIT,
                                                                                                                                                                    totalSamples * 2
                                                                                )
                                                                                            val shorts = ShortArray(totalSamples)
                                                                                                        recorder.startRecording()
                                                                                                                    var leidosTotal = 0
                                                                                                                                while (leidosTotal < totalSamples) {
                                                                                                                                                    val r = recorder.read(shorts, leidosTotal, totalSamples - leidosTotal)
                                                                                                                                                                    if (r > 0) leidosTotal += r
                                                                                                                                }
                                                                                                                                            recorder.stop()
                                                                                                                                                        recorder.release()

                                                                                                                                                                    val floats = FloatArray(totalSamples) { i -> shorts[i] / 32768.0f }
                                                                                                                                                                                val extractor = SpeakerEmbeddingExtractor(
                                                                                                                                                                                                    assetManager = assets,
                                                                                                                                                                                                                    config = SpeakerEmbeddingExtractorConfig(
                                                                                                                                                                                                                                            model = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
                                                                                                                                                                                                                                                                numThreads = 1,
                                                                                                                                                                                                                                                                                    provider = "cpu"
                                                                                                                                                                                                                    )
                                                                                                                                                                                )
                                                                                                                                                                                            val stream = extractor.createStream()
                                                                                                                                                                                                        stream.acceptWaveform(floats, sampleRate)
                                                                                                                                                                                                                    stream.inputFinished()
                                                                                                                                                                                                                                val emb = extractor.compute(stream)
                                                                                                                                                                                                                                            stream.release()
                                                                                                                                                                                                                                                        extractor.release()

                                                                                                                                                                                                                                                                    DataOutputStream(File(filesDir, "mi_voz.vec").outputStream()).use { dos ->
                                                                                                                                                                                                                                                                                    dos.writeInt(emb.size)
                                                                                                                                                                                                                                                                                                    for (v in emb) dos.writeFloat(v)
                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                runOnUiThread {
                                                                                                                                                                                                                                                                                                    statusText.text = "Huella vocal guardada (${emb.size} dims)."
                                                                                                                                                                                                                                                                                }
                                        }.start()
                    }
}

                                                                                                                                                                                                                    )
                                                                                )
                                                                                                                                                                        }
                                                                                                                                                }
                                                                                                            }
                                                }
            }
}