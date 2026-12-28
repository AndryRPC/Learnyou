package com.k2fsa.sherpa.onnx

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal

/**
 * Bloqueo local con huella o clave del teléfono (BiometricPrompt nativo en API 30+,
 * fallback a KeyguardManager en API 21–29). No reemplaza la autenticación del servidor,
 * pero protege la entrada a la app y el acceso a los tokens guardados.
 */
object BloqueoApp {
    const val REQ_CODE = 707
    private const val TIMEOUT_MS = 60_000L

    @Volatile private var ultimoDesbloqueoMs = 0L
    @Volatile private var promptEnCurso = false

    fun estaHabilitado(ctx: Context): Boolean =
        ctx.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE).getBoolean("bloqueo_biometrico", true)

    fun ponerHabilitado(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(Ajustes.PREFS, Context.MODE_PRIVATE).edit().putBoolean("bloqueo_biometrico", on).apply()
    }

    fun disponible(ctx: Context): Boolean {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) km.isDeviceSecure else km.isKeyguardSecure
    }

    fun necesitaBloqueo(ctx: Context): Boolean {
        if (!estaHabilitado(ctx) || !disponible(ctx)) return false
        return ultimoDesbloqueoMs == 0L || (System.currentTimeMillis() - ultimoDesbloqueoMs) > TIMEOUT_MS
    }

    fun marcarDesbloqueado() {
        ultimoDesbloqueoMs = System.currentTimeMillis()
        promptEnCurso = false
    }

    fun marcarBloqueado() {
        ultimoDesbloqueoMs = 0L
        promptEnCurso = false
    }

    fun solicitar(activity: Activity, onOk: () -> Unit, onFail: (String) -> Unit) {
        if (!necesitaBloqueo(activity)) { onOk(); return }
        if (promptEnCurso) return
        promptEnCurso = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val prompt = BiometricPrompt.Builder(activity)
                    .setTitle("Desbloquear Oido Memoria")
                    .setSubtitle("Usa tu huella o la clave del teléfono")
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()
                prompt.authenticate(
                    CancellationSignal(),
                    activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            marcarDesbloqueado()
                            onOk()
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            promptEnCurso = false
                            onFail(errString?.toString() ?: "Autenticación cancelada")
                        }
                        override fun onAuthenticationFailed() {
                            // Permite reintentar dentro del mismo prompt del sistema.
                        }
                    }
                )
                return
            } catch (_: Throwable) {
                promptEnCurso = false
            }
        }

        try {
            val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            @Suppress("DEPRECATION")
            val intent = km?.createConfirmDeviceCredentialIntent(
                "Desbloquear Oido Memoria",
                "Confirma tu clave o patrón del teléfono"
            )
            if (intent != null) {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, REQ_CODE)
            } else {
                marcarDesbloqueado()
                onOk()
            }
        } catch (e: Throwable) {
            promptEnCurso = false
            onFail(e.message ?: "No se pudo abrir el bloqueo del teléfono")
        }
    }

    fun manejarResultado(requestCode: Int, resultCode: Int, onOk: () -> Unit, onFail: () -> Unit): Boolean {
        if (requestCode != REQ_CODE) return false
        promptEnCurso = false
        if (resultCode == Activity.RESULT_OK) {
            marcarDesbloqueado()
            onOk()
        } else {
            onFail()
        }
        return true
    }
}
