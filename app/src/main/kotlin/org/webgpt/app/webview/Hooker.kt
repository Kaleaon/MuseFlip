package org.webgpt.app.webview

import android.content.Context
import android.content.pm.ProviderInfo
import android.os.IBinder
import android.util.Log
import org.webgpt.app.BuildConfig
import java.lang.reflect.Proxy

/**
 * The three runtime hooks that make the in-app WebView switcher work.
 *
 *  1. [hookServiceManagerService] is THE SWITCH. It replaces the cached IBinder for
 *     "webviewupdate" in `android.os.ServiceManager.sCache` with a Proxy. When
 *     WebViewFactory asks for `android.webkit.IWebViewUpdateService`, the proxy
 *     returns another Proxy that swaps the `packageInfo` returned by
 *     `waitForAndGetProvider()` with the user's chosen PackageInfo.
 *  2. [hookPackageManager] is always installed. It replaces
 *     `ActivityThread.sPackageManager` with a Proxy (see [IPackageManagerProxy]).
 *  3. [hookInstallContentProviders] is optional. It installs a synthetic provider
 *     with authority `<webview-package>.DeveloperModeContentProvider`, which
 *     Chromium WebView queries for developer-mode flag overrides.
 *
 * All hooks are process-scoped and do not affect any other app.
 */
object Hooker {

    private const val TAG = "Hooker"
    private const val WEBVIEW_UPDATE_SERVICE_NAME = "webviewupdate"
    private const val ACTIVITY_THREAD = "android.app.ActivityThread"

    // 1. The WebView switch

    @JvmStatic
    fun hookServiceManagerService() {
        try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val originalBinder = serviceManager.getMethod("getService", String::class.java)
                .invoke(null, WEBVIEW_UPDATE_SERVICE_NAME) as IBinder?
            if (originalBinder == null) {
                Log.w(TAG, "getService($WEBVIEW_UPDATE_SERVICE_NAME) returned null; not hooking")
                return
            }
            if (isOurProxy(originalBinder, IServiceManagerProxy::class.java)) {
                // Already hooked in this process: wrapping our own proxy
                // again would stack a second swap layer for no gain.
                Log.i(TAG, "ServiceManager already hooked; not wrapping twice")
                return
            }
            val binderProxy = Proxy.newProxyInstance(
                serviceManager.classLoader,
                arrayOf(IBinder::class.java),
                IServiceManagerProxy(originalBinder)
            )
            @Suppress("UNCHECKED_CAST")
            val cache = serviceManager.getDeclaredField("sCache")
                .apply { isAccessible = true }
                .get(null) as MutableMap<String, Any>
            cache[WEBVIEW_UPDATE_SERVICE_NAME] = binderProxy
            Log.i(TAG, "ServiceManager hooked for $WEBVIEW_UPDATE_SERVICE_NAME")
        } catch (t: Throwable) {
            Log.e(TAG, "hookServiceManagerService failed", t)
            throw RuntimeException("Failed to hook ServiceManager", t)
        }
    }

    // 2. PackageManager proxy

    @JvmStatic
    fun hookPackageManager(context: Context) {
        try {
            val activityThreadClass = Class.forName(ACTIVITY_THREAD)
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)

            val sPackageManager = activityThreadClass.getDeclaredField("sPackageManager")
                .apply { isAccessible = true }
            val originalPM = sPackageManager.get(activityThread)
            if (originalPM == null) {
                Log.w(TAG, "sPackageManager is null; not hooking")
                return
            }

            val iPackageManager = Class.forName("android.content.pm.IPackageManager")
            // Reuse our own proxy if a previous install left one in place;
            // wrapping it again would answer the two lied-about calls
            // through two layers and delegate everything else twice over.
            val pmProxy = if (isOurProxy(originalPM, IPackageManagerProxy::class.java)) {
                originalPM
            } else {
                Proxy.newProxyInstance(
                    iPackageManager.classLoader,
                    arrayOf(iPackageManager),
                    IPackageManagerProxy(context, originalPM)
                )
            }
            sPackageManager.set(activityThread, pmProxy)

            // Also overwrite mPM on the ApplicationPackageManager held by `context`.
            val pm = context.packageManager
            try {
                pm.javaClass.getDeclaredField("mPM").apply { isAccessible = true }.set(pm, pmProxy)
            } catch (t: Throwable) {
                // Some Android versions rename this field, and the set can
                // also be refused outright. Best effort either way: the
                // sPackageManager swap above already stands, so this must
                // not report the whole hook as failed.
                Log.w(TAG, "mPM overwrite failed on ${pm.javaClass.name}", t)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "hookPackageManager failed", t)
        }
    }

    // 3. Synthetic DeveloperModeContentProvider

    @JvmStatic
    fun hookInstallContentProviders(context: Context) {
        try {
            val activityThreadClass = Class.forName(ACTIVITY_THREAD)
            val activityThread = activityThreadClass.getDeclaredField("sCurrentActivityThread")
                .apply { isAccessible = true }
                .get(null)
            if (activityThread == null) {
                Log.w(TAG, "sCurrentActivityThread is null; not hooking provider")
                return
            }

            val provider = WebViewUtil.currentProvider
            if (provider == null) {
                Log.w(TAG, "No current provider; not hooking provider")
                return
            }
            if (provider.packageName.isNullOrBlank()) {
                // Installing under a blank authority would register a
                // provider Chromium never asks for, at best.
                Log.w(TAG, "Current provider names no package; not hooking provider")
                return
            }
            val authority = "${provider.packageName}.DeveloperModeContentProvider"

            activityThreadClass
                .getDeclaredMethod("installContentProviders", Context::class.java, List::class.java)
                .apply { isAccessible = true }
                .invoke(activityThread, context, listOf(createProviderInfo(context, authority)))
            Log.i(TAG, "Installed DeveloperModeContentProvider for $authority")
        } catch (t: Throwable) {
            Log.e(TAG, "hookInstallContentProviders failed", t)
        }
    }

    /** True when [candidate] is a dynamic proxy already carrying one of our handlers. */
    private fun isOurProxy(candidate: Any, handlerType: Class<*>): Boolean =
        // Guarded: getInvocationHandler throws on anything that is not
        // a proxy instance, and a candidate whose class merely looks
        // like one must read as "not ours", not abort the hook.
        runCatching {
            Proxy.isProxyClass(candidate.javaClass) &&
                handlerType.isInstance(Proxy.getInvocationHandler(candidate))
        }.getOrDefault(false)

    private fun createProviderInfo(context: Context, authority: String) = ProviderInfo().apply {
        name = DeveloperModeContentProvider::class.java.name
        packageName = BuildConfig.APPLICATION_ID
        this.authority = authority
        applicationInfo = try {
            context.packageManager.getApplicationInfo(context.packageName, 0)
        } catch (t: Throwable) {
            // Should never happen for our own package, but a dying package
            // service can answer with more than NameNotFoundException, and
            // the context already holds the same ApplicationInfo.
            Log.w(TAG, "Own ApplicationInfo lookup failed; using the context copy", t)
            context.applicationInfo
        }
    }
}
