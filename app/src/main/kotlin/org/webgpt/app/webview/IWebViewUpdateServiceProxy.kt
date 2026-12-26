package org.webgpt.app.webview

import android.os.IBinder
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method

/**
 * InvocationHandler for `android.webkit.IWebViewUpdateService`.
 *
 * The constructor turns the original IBinder into the real service handle with
 * `IWebViewUpdateService.Stub.asInterface(binder)`. Every method is delegated
 * to that real service EXCEPT `waitForAndGetProvider()`: the `packageInfo`
 * field of its result is overwritten with the user's chosen PackageInfo, so
 * WebViewFactory loads the chosen WebView APK instead of the system default.
 */
class IWebViewUpdateServiceProxy(remoteBinder: IBinder, stubClass: Class<*>) : InvocationHandler {

    // No fallback to the raw IBinder here: this handler is invoked with
    // IWebViewUpdateService methods, which an IBinder does not have, so
    // delegating to it would throw on every call and break WebView
    // creation. Failing construction instead lets the caller hand the
    // real binder back, and the system default provider loads.
    private val remoteService: Any =
        stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, remoteBinder)
            ?: throw IllegalStateException("IWebViewUpdateService.asInterface returned null")

    override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
        val identity = proxyIdentity(proxy, method, args, "MuseFlip WebView update-service proxy")
        if (identity !== NotIdentityCall) return identity
        // Pass `args` straight through: methods with parameters
        // (getWebViewPackagesForUser(int), ...) must keep working.
        val result = method.invokeOn(remoteService, args)
        if (method.name == "waitForAndGetProvider" && result != null) {
            swapPackageInfo(result)
        }
        return result
    }

    private fun swapPackageInfo(response: Any) {
        // The whole swap, log lines included, fails alone: this runs
        // inside WebViewFactory's provider ask, and a failure here
        // must leave the system's own answer standing, never surface
        // as an undeclared error that takes WebView creation down.
        try {
            val chosen = WebViewUtil.customProvider
            if (chosen == null) {
                Log.w(TAG, "waitForAndGetProvider: no custom provider chosen, returning default")
                return
            }
            response.javaClass.getDeclaredField("packageInfo").apply { isAccessible = true }.set(response, chosen)
            Log.i(TAG, "Swapped packageInfo to ${chosen.packageName}")
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "Failed to swap packageInfo", t) }
        }
    }

    private companion object {
        const val TAG = "IWebViewUpdateServiceProxy"
    }
}
