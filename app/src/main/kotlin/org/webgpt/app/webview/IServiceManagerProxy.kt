package org.webgpt.app.webview

import android.os.IBinder
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * InvocationHandler for the proxied IBinder stored in
 * `ServiceManager.sCache["webviewupdate"]`.
 *
 * Every IBinder method is delegated to the original binder EXCEPT
 * `queryLocalInterface("android.webkit.IWebViewUpdateService")`, which returns
 * an [IWebViewUpdateServiceProxy]. That proxy intercepts
 * `waitForAndGetProvider()` and swaps the packageInfo.
 */
class IServiceManagerProxy(private val remoteBinder: IBinder) : InvocationHandler {

    override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
        val identity = proxyIdentity(proxy, method, args, "MuseFlip webviewupdate binder proxy")
        if (identity !== NotIdentityCall) return identity
        if (method.name == "queryLocalInterface" &&
            args?.firstOrNull() as? String == UPDATE_SERVICE_INTERFACE
        ) {
            try {
                return Proxy.newProxyInstance(
                    remoteBinder.javaClass.classLoader,
                    arrayOf(Class.forName(UPDATE_SERVICE_INTERFACE)),
                    IWebViewUpdateServiceProxy(remoteBinder, Class.forName("$UPDATE_SERVICE_INTERFACE\$Stub"))
                )
            } catch (t: Throwable) {
                // The interface or its Stub is not shaped as expected on
                // this Android build. Handing the real binder's own answer
                // back loads the system default provider; letting the
                // failure escape would surface inside WebViewFactory as an
                // undeclared error and take WebView creation down with it.
                Log.e(TAG, "update-service proxy failed; using system default provider", t)
            }
        }
        // transact, pingInterface, getInterfaceDescriptor, asBinder, isBinderAlive, ...
        return method.invokeOn(remoteBinder, args)
    }

    private companion object {
        const val TAG = "IServiceManagerProxy"
        const val UPDATE_SERVICE_INTERFACE = "android.webkit.IWebViewUpdateService"
    }
}
