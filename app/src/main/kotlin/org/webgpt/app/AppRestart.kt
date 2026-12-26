package org.webgpt.app

import android.app.Activity
import android.content.Intent
import android.os.Process
import android.util.Log
import android.widget.Toast

/**
 * Relaunches the app in a fresh process. A new process is required to load a
 * different WebView implementation, because the WebView provider is fixed for
 * the lifetime of a process.
 *
 * Fail-soft: the old process is only finished and killed once the relaunch
 * has actually started. If there is no launch intent (launcher entry
 * disabled or missing) or starting it throws, killing anyway would close
 * the app with nothing to reopen it and no word about why — the change
 * that needed the restart is already saved, so instead say so and stay
 * open; closing and reopening by hand applies it. Callers that cannot
 * carry on without the restart (the forced WebView gate, which has no
 * page behind it) check the result and finish themselves.
 *
 * @return true when the relaunch started and this process is going away.
 */
internal fun Activity.restartApp(): Boolean {
    val started = try {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch == null) {
            false
        } else {
            launch.addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK
            )
            startActivity(launch)
            true
        }
    } catch (t: Throwable) {
        runCatching { Log.e(SiteConfig.LOG_TAG, "restartApp failed to relaunch", t) }
        false
    }
    if (!started) {
        try {
            Toast.makeText(this, R.string.restart_failed, Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            // Even the toast must not crash the caller (dead window token etc.).
        }
        return false
    }
    // Each step alone: finishing must not keep the kill from
    // happening (two processes would share the saved choice), and
    // neither may throw back into the caller that asked to restart.
    runCatching { finishAffinity() }
    runCatching { Process.killProcess(Process.myPid()) }
    return true
}
