package org.webgpt.app.webview

import android.content.Context
import android.content.pm.PackageManager
import org.webgpt.app.App
import org.webgpt.app.appPrefs
import org.webgpt.app.prefBoolean
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method

/**
 * InvocationHandler for `android.content.pm.IPackageManager`.
 *
 * Lies about two things:
 *  - `hasSystemFeature("android.hardware.audio.low_latency")` returns true
 *    (Chromium WebView enables low-latency audio when this is set).
 *  - `getComponentEnabledSetting(...DeveloperModeState...)` returns ENABLED, but
 *    only when the user turned on "Optimize WebView performance" in the picker.
 *
 * Every other method is delegated to the real IPackageManager.
 */
class IPackageManagerProxy(
    private val context: Context,
    private val packageManager: Any
) : InvocationHandler {

    override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
        val identity = proxyIdentity(proxy, method, args, "MuseFlip package-manager proxy")
        if (identity !== NotIdentityCall) return identity
        // Only the two lied-about calls look at their first argument,
        // and only through a guard: stringifying every argument of
        // every package-manager call Chromium makes is wasted work,
        // and one argument whose toString throws must not break a
        // query the real package manager could have answered.
        when (method.name) {
            "hasSystemFeature" ->
                if (args?.firstOrNull() as? String == FEATURE_LOW_LATENCY_AUDIO) return true
            "getComponentEnabledSetting" -> {
                val firstArg = runCatching { args?.firstOrNull()?.toString() }.getOrNull()
                if (firstArg != null && DEVELOPER_MODE_STATE in firstArg && isOptimizeEnabled()) {
                    return PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                }
            }
        }
        return method.invokeOn(packageManager, args)
    }

    private fun isOptimizeEnabled(): Boolean = try {
        context.appPrefs.prefBoolean(App.PREF_WEBVIEW_OPTIMIZE, false)
    } catch (t: Throwable) {
        // This runs inside Chromium's package-manager calls. Opening
        // the prefs file sits outside the fail-soft prefBoolean read,
        // and a throw here would break the caller's query instead of
        // merely leaving the developer-mode answer at the real
        // package manager's own. Unreadable means not optimized.
        false
    }

    private companion object {
        const val FEATURE_LOW_LATENCY_AUDIO = "android.hardware.audio.low_latency"
        const val DEVELOPER_MODE_STATE = "devui.DeveloperModeState"
    }
}
