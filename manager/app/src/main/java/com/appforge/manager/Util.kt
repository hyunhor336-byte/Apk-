package com.appforge.manager

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/** Stores the lock entry (JSON from the web UI) for each protected package. */
object Locks {
    private fun p(c: Context) = c.getSharedPreferences("locks", Context.MODE_PRIVATE)
    fun put(c: Context, pkg: String, entry: String) = p(c).edit().putString(pkg, entry).apply()
    fun remove(c: Context, pkg: String) = p(c).edit().remove(pkg).apply()
    fun get(c: Context, pkg: String): String? = p(c).getString(pkg, null)
    fun has(c: Context, pkg: String): Boolean = p(c).contains(pkg)
}

object Bio {
    private const val AUTH =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK

    /** Uses whatever biometric the phone has enrolled (fingerprint or face). */
    fun prompt(act: FragmentActivity, title: String, cb: (Boolean) -> Unit) {
        if (BiometricManager.from(act).canAuthenticate(AUTH) != BiometricManager.BIOMETRIC_SUCCESS) {
            cb(false)
            return
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setNegativeButtonText(act.getString(R.string.cancel))
            .setAllowedAuthenticators(AUTH)
            .build()
        val bp = BiometricPrompt(
            act,
            ContextCompat.getMainExecutor(act),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = cb(true)
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = cb(false)
            }
        )
        bp.authenticate(info)
    }
}

fun guardEnabled(ctx: Context): Boolean {
    val me = ComponentName(ctx, GuardService::class.java)
    val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    return s.split(':').any { ComponentName.unflattenFromString(it) == me }
}
