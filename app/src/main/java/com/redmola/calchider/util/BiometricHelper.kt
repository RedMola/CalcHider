package com.redmola.calchider.util

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import com.redmola.calchider.R

/**
 * Fingerprint / face unlock prompt using the platform API (Android 9 / API 28 and newer).
 * Uses the platform class directly so no extra library is needed.
 */
object BiometricHelper {

    fun isAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val manager = context.getSystemService(BiometricManager::class.java) ?: return false
            return manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                BiometricManager.BIOMETRIC_SUCCESS
        }
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager ?: return false
        val pm = context.packageManager
        return keyguard.isDeviceSecure &&
            (pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) ||
                pm.hasSystemFeature("android.hardware.face"))
    }

    fun show(activity: Activity, onSuccess: () -> Unit, onError: (() -> Unit)? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isAvailable(activity)) {
            onError?.invoke()
            return
        }
        showApi28(activity, onSuccess, onError)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun showApi28(activity: Activity, onSuccess: () -> Unit, onError: (() -> Unit)?) {
        val executor = activity.mainExecutor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.biometric_title))
                .setNegativeButton(activity.getString(R.string.cancel), executor) { _, _ -> onError?.invoke() }
                .build()
            prompt.authenticate(
                CancellationSignal(),
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = onSuccess()
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = onError?.invoke() ?: Unit
                }
            )
        } else {
            // Android 9: negative button is not available on every build, keep the prompt simple.
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.biometric_title))
                .build()
            prompt.authenticate(
                CancellationSignal(),
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = onSuccess()
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = onError?.invoke() ?: Unit
                }
            )
        }
    }
}
