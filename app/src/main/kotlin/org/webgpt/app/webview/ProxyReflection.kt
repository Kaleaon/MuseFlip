package org.webgpt.app.webview

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Calls this method on [target] and rethrows the callee's own exception.
 *
 * Plain `Method.invoke` wraps every exception in an [InvocationTargetException].
 * Inside a dynamic proxy that wrapper is not declared by the interface, so the
 * caller would see an `UndeclaredThrowableException` instead of the real error
 * (for example a `RemoteException`). The three proxy handlers in this package
 * all delegate through this function.
 */
internal fun Method.invokeOn(target: Any, args: Array<out Any?>?): Any? =
    try {
        invoke(target, *(args ?: emptyArray<Any?>()))
    } catch (e: InvocationTargetException) {
        throw e.targetException ?: e
    }

/** Marks "not an identity call" apart from an identity answer of null. */
internal object NotIdentityCall

/**
 * Answers equals/hashCode/toString for a dynamic proxy, or returns
 * [NotIdentityCall] for any other method.
 *
 * Delegating these to the wrapped object breaks the proxy's own
 * identity: equals(proxy) asked the wrapped object whether it equals
 * the proxy and answered false, so the proxy was not equal to itself
 * and any collection keyed on it misbehaved. Identity is the
 * wrapper's, never the wrapped object's.
 */
internal fun proxyIdentity(
    proxy: Any?,
    method: Method,
    args: Array<out Any?>?,
    name: String
): Any? = when (method.name) {
    "equals" -> proxy != null && proxy === args?.firstOrNull()
    "hashCode" -> System.identityHashCode(proxy)
    "toString" -> name
    else -> NotIdentityCall
}
