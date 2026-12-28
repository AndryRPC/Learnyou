package com.k2fsa.sherpa.onnx

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente ligero de Supabase Auth (sin dependencias externas ni secretos privados).
 * Solo incluye la URL pública y la clave publicable (sb_publishable_...).
 * La sesión (access_token / refresh_token) se guarda cifrada en SecureStore (Android Keystore).
 */
object SupabaseAuth {
    const val DEFAULT_URL = "https://tauuheqawpcmsxmtxecs.supabase.co"
    const val PUBLISHABLE_KEY = "sb_publishable_eCKEekVyM2zLZHaI400RPw__uRmLh-Y"

    private const val K_ACCESS = "sb_access_token"
    private const val K_REFRESH = "sb_refresh_token"
    private const val K_EXPIRES_MS = "sb_expires_ms"
    private const val K_EMAIL = "sb_user_email"

    private val refreshLock = Any()

    fun urlBase(ctx: Context): String {
        val guardada = (ctx.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)
            .getString("supabase_url", "") ?: "").trim().trimEnd('/')
        return if (guardada.startsWith("https://")) guardada else DEFAULT_URL
    }

    fun emailUsuario(ctx: Context): String = SecureStore.leer(ctx, K_EMAIL)

    fun tieneSesion(ctx: Context): Boolean =
        SecureStore.leer(ctx, K_REFRESH).isNotEmpty() || SecureStore.leer(ctx, K_ACCESS).isNotEmpty()

    fun tieneCredencialPara(ctx: Context, legacyKey: String): Boolean =
        tieneSesion(ctx) || SecureStore.leer(ctx, legacyKey).isNotEmpty()

    fun guardarSesion(ctx: Context, json: JSONObject) {
        val access = json.optString("access_token", "").trim()
        val refresh = json.optString("refresh_token", "").trim()
        val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
        val user = json.optJSONObject("user")
        val email = user?.optString("email", "")?.trim() ?: ""
        if (access.isNotEmpty()) SecureStore.guardar(ctx, K_ACCESS, access)
        if (refresh.isNotEmpty()) SecureStore.guardar(ctx, K_REFRESH, refresh)
        SecureStore.guardar(ctx, K_EXPIRES_MS, (System.currentTimeMillis() + expiresIn * 1000L).toString())
        if (email.isNotEmpty()) SecureStore.guardar(ctx, K_EMAIL, email)
    }

    fun cerrarSesion(ctx: Context) {
        SecureStore.borrar(ctx, K_ACCESS)
        SecureStore.borrar(ctx, K_REFRESH)
        SecureStore.borrar(ctx, K_EXPIRES_MS)
        SecureStore.borrar(ctx, K_EMAIL)
    }

    /** Inicia sesión con correo y contraseña. Devuelve Pair(ok, mensaje). */
    fun iniciarSesion(ctx: Context, email: String, password: String): Pair<Boolean, String> {
        val base = urlBase(ctx)
        val body = JSONObject().put("email", email.trim()).put("password", password).toString()
        val (codigo, resp) = postJson("$base/auth/v1/token?grant_type=password", body)
        return if (codigo in 200..299) {
            try {
                guardarSesion(ctx, JSONObject(resp))
                true to "Sesión iniciada (${email.trim()})"
            } catch (e: Exception) {
                false to "Respuesta inválida: ${e.message}"
            }
        } else {
            val msg = try {
                val j = JSONObject(resp)
                j.optString("error_description").ifEmpty { j.optString("msg").ifEmpty { j.optString("message", "HTTP $codigo") } }
            } catch (_: Exception) { "HTTP $codigo" }
            false to msg
        }
    }

    /** Devuelve un access_token vigente, renovándolo si faltan menos de 2 minutos. */
    fun obtenerAccessTokenValido(ctx: Context): String {
        synchronized(refreshLock) {
            val access = SecureStore.leer(ctx, K_ACCESS)
            val expMs = SecureStore.leer(ctx, K_EXPIRES_MS).toLongOrNull() ?: 0L
            if (access.isNotEmpty() && System.currentTimeMillis() < expMs - 120_000L) {
                return access
            }
            val refresh = SecureStore.leer(ctx, K_REFRESH)
            if (refresh.isEmpty()) return access
            val base = urlBase(ctx)
            val body = JSONObject().put("refresh_token", refresh).toString()
            val (codigo, resp) = postJson("$base/auth/v1/token?grant_type=refresh_token", body)
            return if (codigo in 200..299) {
                try {
                    val j = JSONObject(resp)
                    guardarSesion(ctx, j)
                    j.optString("access_token", access).trim()
                } catch (_: Exception) { access }
            } else if (codigo == 400 || codigo == 401) {
                cerrarSesion(ctx)
                ""
            } else {
                access
            }
        }
    }

    /**
     * Aplica autenticación a una HttpURLConnection:
     * prioriza JWT de Supabase Auth (Authorization: Bearer ...) y mantiene fallback
     * al header legacy (x-token / x-mi-token) si existe un token guardado.
     */
    fun aplicarAuth(ctx: Context, conn: HttpURLConnection, legacyHeader: String, legacyKey: String): Boolean {
        val jwt = obtenerAccessTokenValido(ctx)
        if (jwt.isNotEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer $jwt")
            conn.setRequestProperty("apikey", PUBLISHABLE_KEY)
            return true
        }
        val legacy = SecureStore.leer(ctx, legacyKey)
        if (legacy.isNotEmpty()) {
            conn.setRequestProperty(legacyHeader, legacy)
            return true
        }
        return false
    }

    private fun postJson(url: String, body: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "POST"
            c.connectTimeout = 12000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            c.setRequestProperty("apikey", PUBLISHABLE_KEY)
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = try { stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
            code to text
        } catch (e: Exception) {
            -1 to (e.message ?: e.javaClass.simpleName)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
