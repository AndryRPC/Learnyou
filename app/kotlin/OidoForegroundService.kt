package com.k2fsa.sherpa.onnx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedList
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

data class EntradaEnVivo(
    val id: Long, val hora: String, val hablante: String, val confianza: Int,
    val texto: String, val interpretacion: String, val persona: Int = 0
)

class OidoForegroundService : Service() {

    companion object {
        const val ACTION_START = "START_OIDO"
        const val ACTION_STOP = "STOP_OIDO"
        const val CHANNEL_ID = "oido_memoria_canal"

        val corriendo = AtomicBoolean(false)
        @Volatile var ultimoEstado: String = "Servicio detenido"
        @Volatile var ultimoEnvio: String = "Sin envios aun"
        @Volatile var captandoVozActiva: Boolean = false
        @Volatile var entornoActual: String = "Interior / esperando audio"
        @Volatile var gananciaActiva: Float = 1.0f
        @Volatile var nivelRuidoEtiqueta: String = "Bajo"
        @Volatile var versionFeed: Long = 0L
        @Volatile var metricas: String = ""
        @Volatile var rutaDiagnostico: String = ""

        private val lockHistorial = Any()
        private val historialVivo = LinkedList<EntradaEnVivo>()
        private var contadorEntradas = 0L

        fun agregarEntradaViva(hora: String, hablante: String, confianza: Int, texto: String,
                               interpretacion: String, persona: Int = 0) {
            synchronized(lockHistorial) {
                contadorEntradas++
                historialVivo.addLast(EntradaEnVivo(contadorEntradas, hora, hablante, confianza, texto, interpretacion, persona))
                while (historialVivo.size > 60) historialVivo.removeFirst()
                versionFeed++
            }
        }

        fun obtenerHistorialVivo(): List<EntradaEnVivo> { synchronized(lockHistorial) { return historialVivo.toList() } }

        fun limpiarHistorialVivo() { synchronized(lockHistorial) { historialVivo.clear(); versionFeed++ } }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    private var syncThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            detenerTodo()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        if (corriendo.compareAndSet(false, true)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                ultimoEstado = "Falta permiso de micrófono (RECORD_AUDIO)"
                corriendo.set(false)
                stopSelf()
                return START_NOT_STICKY
            }
            ultimoEstado = "Cargando FastConformer ES..."
            crearCanalNotificacion()
            startForeground(101, construirNotificacion("Escuchando contexto completo..."))
            adquirirWakeLock()
            workerThread = Thread({ buclePrincipalAudio() }, "Learnyou-Service").apply { start() }
        }
        return START_STICKY
    }

    private fun horaLocalCorta(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private fun interpretarTurno(texto: String, hablante: String, confianzaPct: Int, entorno: String): String {
        val lower = texto.lowercase(Locale.ROOT)
        val quien = when (hablante) { "yo" -> "Tu ($confianzaPct%)"; "otro" -> "Interlocutor"; else -> "Voz detectada" }
        val esPregunta = texto.contains("?") ||
            listOf("qué ", "que ", "cómo ", "como ", "cuándo ", "cuando ", "dónde ", "donde ", "por qué ", "cuál ", "cuánto ")
                .any { lower.startsWith(it) || lower.contains(" $it") }
        val esAccion = listOf("hay que", "tenemos que", "voy a", "vamos a", "tengo que", "enviar", "revisar", "hacer",
            "pendiente", "mañana", "recuerda", "configurar", "subir", "instalar", "probar", "llamar", "escribir")
            .any { lower.contains(it) }
        val esTecnicoNegocio = listOf("supabase", "base de datos", "tabla", "código", "codigo", "servidor", "api", "app",
            "modelo", "audio", "whisper", "fastconformer", "github", "apk", "crm", "whatsapp", "cliente", "propuesta",
            "presupuesto", "venta").any { lower.contains(it) }
        val tipoActo = when {
            esPregunta && esTecnicoNegocio -> "Consulta tecnica / proyecto"
            esPregunta -> "Pregunta / solicitud de aclaracion"
            esAccion && esTecnicoNegocio -> "Accion / tarea tecnica pendiente"
            esAccion -> "Compromiso / accion a realizar"
            esTecnicoNegocio -> "Tema tecnico / negocio"
            texto.length >= 90 -> "Intervencion extensa / explicacion"
            else -> "Comentario conversacional"
        }
        return "$quien · $tipoActo · $entorno"
    }

    private fun finito(x: Float): Double = if (x.isNaN() || x.isInfinite()) 0.0 else x.toDouble()

    private fun construirPayload(e: EventoColaLocal): JSONObject {
        val o = JSONObject()
        o.put("id", e.uuid)
        o.put("tipo", e.tipo)
        o.put("hablante", e.hablante)
        if (e.tipo == "voz") o.put("confianza_hablante", finito(e.confianzaHablante))
        if (e.texto != null) o.put("texto", e.texto)
        o.put("sonidos", JSONArray(e.sonidos))
        o.put("entorno", e.entorno)
        o.put("metricas", try { JSONObject(e.metricasJson) } catch (_: Exception) { JSONObject() })
        o.put("creado_en", e.creadoEnIso)
        return o
    }

    private fun buclePrincipalAudio() {
        val prefs = getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)
        val cfgInicial = Ajustes.construirConfig(prefs)
        val miVoz = cargarHuellaVocal()
        val colaDb = ColaOfflineDb(this)
        gananciaActiva = 1.0f

        var vad: Vad? = null
        var speakerExtractor: SpeakerEmbeddingExtractor? = null
        var recognizer: OfflineRecognizer? = null
        var audioTagging: AudioTagging? = null
        var controller: PipelineController? = null

        try {
            val vadLocal = Vad(
                assetManager = assets,
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = "silero_vad.onnx",
                        threshold = Ajustes.valor(prefs, "vad_umbral"),
                        minSilenceDuration = Ajustes.valor(prefs, "vad_silencio_s"),
                        minSpeechDuration = Ajustes.valor(prefs, "vad_min_habla_s"),
                        windowSize = 512,
                        maxSpeechDuration = 25.0f
                    ),
                    sampleRate = 16000, numThreads = 1, provider = "cpu"
                )
            )
            vad = vadLocal

            val spkLocal = SpeakerEmbeddingExtractor(
                assetManager = assets,
                config = SpeakerEmbeddingExtractorConfig(
                    model = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx", numThreads = 1, provider = "cpu"
                )
            )
            speakerExtractor = spkLocal

            val asrLocal = OfflineRecognizer(
                assetManager = assets,
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = "fastconformer-es/encoder.onnx",
                            decoder = "fastconformer-es/decoder.onnx",
                            joiner = "fastconformer-es/joiner.onnx"
                        ),
                        tokens = "fastconformer-es/tokens.txt",
                        numThreads = Ajustes.valor(prefs, "asr_hilos").roundToInt().coerceIn(1, 4),
                        provider = "cpu",
                        modelType = "nemo_transducer"
                    )
                )
            )
            recognizer = asrLocal

            val tagLocal = AudioTagging(
                config = AudioTaggingConfig(
                    model = AudioTaggingModelConfig(ced = "ced-tiny/model.int8.onnx", numThreads = 1, provider = "cpu"),
                    labels = "ced-tiny/class_labels_indices.csv",
                    topK = 3
                ),
                assetManager = assets
            )
            audioTagging = tagLocal

            val listener = object : PipelineListener {
                override fun onEvento(evento: EventoColaLocal) {
                    colaDb.encolar(construirPayload(evento).toString())
                    val texto = evento.texto
                    if (evento.tipo == "voz" && texto != null) {
                        val pct = (evento.confianzaHablante * 100).toInt().coerceAtLeast(0)
                        agregarEntradaViva(horaLocalCorta(), evento.hablante, pct, texto,
                            interpretarTurno(texto, evento.hablante, pct, entornoActual), evento.persona)
                    }
                }
                override fun onEstado(texto: String) { ultimoEstado = texto }
                override fun onVozActiva(activa: Boolean) { captandoVozActiva = activa }
                override fun onEntorno(entorno: String) { entornoActual = entorno }
                override fun onAgc(ganancia: Float, ruidoEtiqueta: String) { gananciaActiva = ganancia; nivelRuidoEtiqueta = ruidoEtiqueta }
            }

            val sincronizador = ColaSincronizador(
                storage = colaDb,
                urlProvider = { SupabaseAuth.urlBase(this) },
                tokenProvider = { SecureStore.leer(this, "clave") },
                onEstado = { ultimoEnvio = it },
                authApplier = { conn -> SupabaseAuth.aplicarAuth(this, conn, "x-mi-token", "clave") }
            )

            // Hilo independiente para sincronizacion de nube: evita congelar metricas/config cuando falla la red.
            syncThread = Thread({
                while (corriendo.get() && !Thread.currentThread().isInterrupted) {
                    try {
                        sincronizador.sincronizarCola()
                        MetricasGlobales.pendientes = colaDb.contarPendientes()
                        MetricasGlobales.apartadosDb = colaDb.contarErrores()
                    } catch (_: Throwable) {}
                    try { Thread.sleep(2000L) } catch (_: InterruptedException) { break }
                }
            }, "Learnyou-CloudSync").apply { isDaemon = true; start() }

            val ctrl = PipelineController(
                context = this,
                initialConfig = cfgInicial,
                vadEngine = SherpaVadEngine(vadLocal),
                asrEngine = SherpaAsrEngine(asrLocal),
                speakerEngine = SherpaSpeakerEngine(spkLocal, miVoz, cfgInicial.umbralVoz, cfgInicial.umbralPersona),
                envTagEngine = SherpaTagEngine(tagLocal, cfgInicial.tagProbEspecifica, cfgInicial.tagProbGenerica),
                listener = listener
            )
            controller = ctrl

            val base = getExternalFilesDir(null) ?: filesDir
            rutaDiagnostico = File(base, "diagnostico_audio").absolutePath
            MetricasGlobales.reiniciar()

            var errorCaptura: String? = null
            ctrl.start { msg -> errorCaptura = msg; corriendo.set(false) }
            ultimoEstado = "Escuchando todo..."

            while (corriendo.get()) {
                ctrl.actualizarConfig(Ajustes.construirConfig(prefs))
                metricas = ctrl.resumenMetricas()
                ctrl.volcarMetricas()
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
            val err = errorCaptura
            if (err != null) ultimoEstado = "Error: $err"
        } catch (e: Throwable) {
            ultimoEstado = "Error: ${e.message}"
        } finally {
            syncThread?.interrupt()
            syncThread = null
            captandoVozActiva = false
            gananciaActiva = 1.0f
            val detenido = controller?.stop() ?: true
            if (detenido) {
                try { vad?.release() } catch (_: Exception) {}
                try { speakerExtractor?.release() } catch (_: Exception) {}
                try { recognizer?.release() } catch (_: Exception) {}
                try { audioTagging?.release() } catch (_: Exception) {}
            }
            try { colaDb.close() } catch (_: Exception) {}
            corriendo.set(false)
        }
    }

    private fun cargarHuellaVocal(): FloatArray? {
        val f = File(filesDir, "mi_voz.vec")
        if (!f.exists()) return null
        return DataInputStream(f.inputStream()).use { dis ->
            val len = dis.readInt()
            FloatArray(len) { dis.readFloat() }
        }
    }

    private fun adquirirWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        // Tope de seguridad de 12 h para evitar wake lock infinito si el servicio quedara huerfano.
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OidoMemoria::AudioLock").apply {
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun detenerTodo() {
        corriendo.set(false)
        syncThread?.interrupt()
        syncThread = null
        captandoVozActiva = false
        gananciaActiva = 1.0f
        ultimoEstado = "Servicio detenido"
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun crearCanalNotificacion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val canal = NotificationChannel(CHANNEL_ID, "Oido Memoria Activo", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
        }
    }

    private fun construirNotificacion(texto: String): Notification {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT
        val abrirIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piAbrir = PendingIntent.getActivity(this, 1, abrirIntent, flags)
        val stopIntent = Intent(this, OidoForegroundService::class.java).apply { action = ACTION_STOP }
        val piStop = PendingIntent.getService(this, 2, stopIntent, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val actionStop = Notification.Action.Builder(
            android.R.drawable.ic_media_pause, "Detener", piStop
        ).build()
        return builder.setContentTitle("Oido Memoria")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(piAbrir)
            .addAction(actionStop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() { detenerTodo(); super.onDestroy() }
}
