package com.k2fsa.sherpa.onnx

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ColaSincronizador(
    private val storage: LocalQueueStorage,
    private val urlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val onEstado: (String) -> Unit
) {
    private class RespuestaHttp(val codigo: Int, val detalle: String)

    private val isSyncing = AtomicBoolean(false)
    @Volatile private var siguienteIntentoMs = 0L
    private var fallos = 0

    fun sincronizarCola() {
        if (!isSyncing.compareAndSet(false, true)) return
        try {
            if (System.currentTimeMillis() < siguienteIntentoMs) return
            val base = urlProvider().trim().trimEnd('/')
            val token = tokenProvider().trim()
            if (base.isEmpty() || token.isEmpty()) {
                val n = storage.contarPendientes()
                if (n > 0) onEstado("Falta URL o Clave (en cola: $n)")
                return
            }
            val endpoint = "$base/functions/v1/ingestar-evento"
            var lotes = 0
            while (lotes < 5) {
                lotes++
                val pendientes = storage.obtenerPendientes(15)
                if (pendientes.isEmpty()) { fallos = 0; return }
                for (fila in pendientes) {
                    val r = enviar(endpoint, token, fila.payload)
                    val c = r.codigo
                    if (c in 200..299) {
                        storage.marcarSincronizado(fila.rowId)
                        MetricasGlobales.enviados.incrementAndGet()
                        fallos = 0
                        onEstado(resumen("Enviado OK (HTTP $c)"))
                    } else if (c == 401 || c == 403) {
                        MetricasGlobales.ultimoErrorNube = "HTTP $c: clave incorrecta"
                        onEstado(resumen("Clave incorrecta (HTTP $c)"))
                        programarReintento(30_000L)
                        return
                    } else if (c == 408 || c == 429 || c >= 500) {
                        storage.registrarReintento(fila.rowId)
                        MetricasGlobales.ultimoErrorNube = "HTTP $c: ${r.detalle}"
                        onEstado(resumen("Servidor ocupado (HTTP $c)"))
                        backoff()
                        return
                    } else if (c in 400..499) {
                        storage.marcarErrorPermanente(fila.rowId, "HTTP $c: ${r.detalle}")
                        MetricasGlobales.apartadosSesion.incrementAndGet()
                        MetricasGlobales.ultimoErrorNube = "HTTP $c: ${r.detalle}"
                        onEstado(resumen("Evento apartado (HTTP $c)"))
                    } else {
                        MetricasGlobales.ultimoErrorNube = "Sin red: ${r.detalle}"
                        onEstado(resumen("Sin red (${r.detalle})"))
                        backoff()
                        return
                    }
                }
                if (pendientes.size < 15) return
            }
        } finally { isSyncing.set(false) }
    }

    private fun resumen(prefijo: String): String =
        "$prefijo | Cola: ${storage.contarPendientes()} | Apartados: ${storage.contarErrores()}"

    private fun backoff() { fallos++; programarReintento(minOf(60_000L, 2_000L shl minOf(fallos, 5))) }
    private fun programarReintento(esperaMs: Long) { siguienteIntentoMs = System.currentTimeMillis() + esperaMs }

    private fun enviar(endpoint: String, token: String, payload: String): RespuestaHttp {
        var aCerrar: HttpURLConnection? = null
        return try {
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            aCerrar = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("x-mi-token", token)
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val codigo = conn.responseCode
            val stream = if (codigo >= 400) conn.errorStream else conn.inputStream
            val cuerpo = try { stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
            RespuestaHttp(codigo, cuerpo.take(200))
        } catch (e: Exception) {
            RespuestaHttp(-1, e.javaClass.simpleName)
        } finally {
            try { aCerrar?.disconnect() } catch (_: Exception) {}
        }
    }
}
