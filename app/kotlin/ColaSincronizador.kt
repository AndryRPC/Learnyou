package com.k2fsa.sherpa.onnx

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ColaSincronizador(
    private val storage: LocalQueueStorage,
    private val urlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val onEstado: (String) -> Unit,
    private val authApplier: ((HttpURLConnection) -> Boolean)? = null
) {
    private class RespuestaHttp(val codigo: Int, val detalle: String, val retryAfterMs: Long = 0L)

    private val isSyncing = AtomicBoolean(false)
    @Volatile private var siguienteIntentoMs = 0L
    private var fallos = 0

    fun sincronizarCola() {
        if (!isSyncing.compareAndSet(false, true)) return
        try {
            if (System.currentTimeMillis() < siguienteIntentoMs) return
            val base = urlProvider().trim().trimEnd('/')
            val token = tokenProvider().trim()
            if (base.isEmpty() || (authApplier == null && token.isEmpty())) {
                val n = storage.contarPendientes()
                if (n > 0) onEstado("Falta URL o Clave/Sesión (en cola: $n)")
                return
            }
            val endpoint = "$base/functions/v1/ingestar-evento"
            var lotes = 0
            while (lotes < 5) {
                lotes++
                val pendientes = storage.obtenerPendientes(25)
                if (pendientes.isEmpty()) { fallos = 0; return }

                val arr = JSONArray()
                val validos = ArrayList<FilaCola>()
                val porUuid = HashMap<String, FilaCola>()
                for (fila in pendientes) {
                    try {
                        val obj = JSONObject(fila.payload)
                        arr.put(obj)
                        validos.add(fila)
                        if (fila.uuid.isNotEmpty()) porUuid[fila.uuid.lowercase()] = fila
                    } catch (e: Exception) {
                        storage.marcarErrorPermanente(fila.rowId, "JSON invalido local: ${e.message}")
                        MetricasGlobales.apartadosSesion.incrementAndGet()
                    }
                }
                if (validos.isEmpty()) continue

                val body = JSONObject().put("eventos", arr).toString()
                val r = enviar(endpoint, token, body)
                val c = r.codigo
                if (c in 200..299) {
                    val json = try { JSONObject(r.detalle) } catch (_: Exception) { null }
                    val aceptadosArr = json?.optJSONArray("aceptados")
                    val rechazadosArr = json?.optJSONArray("rechazados")
                    if (aceptadosArr != null) {
                        val okIds = ArrayList<Long>()
                        for (i in 0 until aceptadosArr.length()) {
                            porUuid[aceptadosArr.optString(i).lowercase()]?.let { okIds.add(it.rowId) }
                        }
                        if (okIds.isNotEmpty()) {
                            storage.marcarSincronizados(okIds)
                            MetricasGlobales.enviados.addAndGet(okIds.size.toLong())
                        }
                        if (rechazadosArr != null) {
                            for (i in 0 until rechazadosArr.length()) {
                                val rec = rechazadosArr.optJSONObject(i) ?: continue
                                val fila = porUuid[rec.optString("id").lowercase()] ?: continue
                                storage.marcarErrorPermanente(fila.rowId, rec.optString("error", "rechazado"))
                                MetricasGlobales.apartadosSesion.incrementAndGet()
                            }
                        }
                    } else {
                        storage.marcarSincronizados(validos.map { it.rowId })
                        MetricasGlobales.enviados.addAndGet(validos.size.toLong())
                    }
                    fallos = 0
                    onEstado(resumen("Lote OK (${validos.size})"))
                } else if (c == 401 || c == 403) {
                    MetricasGlobales.ultimoErrorNube = "HTTP $c: clave incorrecta"
                    onEstado(resumen("Clave incorrecta (HTTP $c)"))
                    programarReintento(30_000L)
                    return
                } else if (c == 408 || c == 429 || c >= 500) {
                    storage.registrarReintentos(validos.map { it.rowId })
                    MetricasGlobales.ultimoErrorNube = "HTTP $c: ${r.detalle.take(160)}"
                    onEstado(resumen("Servidor ocupado (HTTP $c)"))
                    if (r.retryAfterMs > 0L) programarReintento(r.retryAfterMs) else backoff()
                    return
                } else if (c in 400..499) {
                    // Un lote malformado se aisla fila por fila para no perder eventos validos.
                    if (validos.size > 1) {
                        for (fila in validos) {
                            val r1 = enviar(endpoint, token, fila.payload)
                            if (r1.codigo in 200..299) {
                                storage.marcarSincronizado(fila.rowId)
                                MetricasGlobales.enviados.incrementAndGet()
                            } else if (r1.codigo in 400..499 && r1.codigo != 408 && r1.codigo != 429) {
                                storage.marcarErrorPermanente(fila.rowId, "HTTP ${r1.codigo}: ${r1.detalle.take(160)}")
                                MetricasGlobales.apartadosSesion.incrementAndGet()
                            } else {
                                storage.registrarReintento(fila.rowId)
                                backoff()
                                return
                            }
                        }
                    } else {
                        storage.marcarErrorPermanente(validos[0].rowId, "HTTP $c: ${r.detalle.take(160)}")
                        MetricasGlobales.apartadosSesion.incrementAndGet()
                    }
                    MetricasGlobales.ultimoErrorNube = "HTTP $c: ${r.detalle.take(160)}"
                    onEstado(resumen("Evento apartado (HTTP $c)"))
                } else {
                    MetricasGlobales.ultimoErrorNube = "Sin red: ${r.detalle}"
                    onEstado(resumen("Sin red (${r.detalle})"))
                    backoff()
                    return
                }
                if (pendientes.size < 25) return
            }
        } finally { isSyncing.set(false) }
    }

    private fun resumen(prefijo: String): String =
        "$prefijo | Cola: ${storage.contarPendientes()} | Apartados: ${storage.contarErrores()}"

    private fun backoff() { fallos++; programarReintento(minOf(60_000L, 2_000L shl minOf(fallos, 5))) }
    private fun programarReintento(esperaMs: Long) { siguienteIntentoMs = System.currentTimeMillis() + esperaMs }

    private fun parseRetryAfterMs(conn: HttpURLConnection): Long {
        val raw = conn.getHeaderField("Retry-After")?.trim() ?: return 0L
        val secs = raw.toLongOrNull() ?: return 0L
        return (secs * 1000L).coerceIn(1000L, 10 * 60_000L)
    }

    private fun enviar(endpoint: String, token: String, payload: String): RespuestaHttp {
        var aCerrar: HttpURLConnection? = null
        return try {
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            aCerrar = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            val okAuth = authApplier?.invoke(conn) ?: run {
                if (token.isNotEmpty()) { conn.setRequestProperty("x-mi-token", token); true } else false
            }
            if (!okAuth) return RespuestaHttp(401, "Falta sesión o Clave")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val codigo = conn.responseCode
            val stream = if (codigo >= 400) conn.errorStream else conn.inputStream
            val cuerpo = try { stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
            RespuestaHttp(codigo, cuerpo.take(4000), if (codigo == 429) parseRetryAfterMs(conn) else 0L)
        } catch (e: Exception) {
            RespuestaHttp(-1, e.javaClass.simpleName)
        } finally {
            try { aCerrar?.disconnect() } catch (_: Exception) {}
        }
    }
}
