package com.k2fsa.sherpa.onnx

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Almacén cifrado local (AES-256-GCM) respaldado por Android Keystore.
 * Nunca guarda secretos en texto plano en SharedPreferences y migra automáticamente
 * las claves heredadas ("clave", "cerebro_token") borrándolas del almacén antiguo.
 */
object SecureStore {
    private const val PREFS_SEC = "oido_secure_prefs"
    private const val KEY_ALIAS = "learnyou_master_aes_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private val lock = Any()

    private fun prefsSec(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)

    private fun prefsLegacy(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE)

    private fun obtenerOLlaveMaestra(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(false)
        }
        gen.init(builder.build())
        return gen.generateKey()
    }

    private fun cifrar(plano: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, obtenerOLlaveMaestra())
        val iv = cipher.iv
        val enc = cipher.doFinal(plano.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + enc.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(enc, 0, out, iv.size, enc.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun descifrar(b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        if (raw.size <= IV_LEN) return ""
        val iv = raw.copyOfRange(0, IV_LEN)
        val ct = raw.copyOfRange(IV_LEN, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, obtenerOLlaveMaestra(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    fun guardar(ctx: Context, clave: String, valor: String) {
        synchronized(lock) {
            val limpio = valor.trim()
            val ed = prefsSec(ctx).edit()
            if (limpio.isEmpty()) {
                ed.remove(clave)
            } else {
                try {
                    ed.putString(clave, cifrar(limpio))
                } catch (_: Throwable) {
                    return
                }
            }
            ed.apply()
            // Asegura que no quede copia en texto plano en preferencias heredadas.
            val leg = prefsLegacy(ctx)
            if (leg.contains(clave)) leg.edit().remove(clave).apply()
        }
    }

    fun leer(ctx: Context, clave: String): String {
        synchronized(lock) {
            val pSec = prefsSec(ctx)
            val enc = pSec.getString(clave, null)
            if (!enc.isNullOrEmpty()) {
                return try {
                    descifrar(enc)
                } catch (_: Throwable) {
                    pSec.edit().remove(clave).apply()
                    ""
                }
            }
            // Migración transparente desde preferencias sin cifrar.
            val leg = prefsLegacy(ctx)
            val legacyVal = (leg.getString(clave, "") ?: "").trim()
            if (legacyVal.isNotEmpty()) {
                guardar(ctx, clave, legacyVal)
                leg.edit().remove(clave).apply()
                return legacyVal
            }
            return ""
        }
    }

    fun borrar(ctx: Context, clave: String) {
        synchronized(lock) {
            prefsSec(ctx).edit().remove(clave).apply()
            val leg = prefsLegacy(ctx)
            if (leg.contains(clave)) leg.edit().remove(clave).apply()
        }
    }

    fun migrarLegacy(ctx: Context) {
        leer(ctx, "clave")
        leer(ctx, "cerebro_token")
    }
}
