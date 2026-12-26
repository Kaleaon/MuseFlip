package org.webgpt.app.webview

import android.content.Context
import android.content.pm.PackageInfo
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import org.webgpt.app.R
import org.webgpt.app.appPrefs
import org.webgpt.app.prefString

/**
 * RecyclerView adapter for the "Installed" tab of [WebViewManagerDialog].
 *
 * One row per installed WebView provider (including the default): icon, name,
 * package name, version and a radio button. Pressing a row only marks it and
 * redraws all rows so the new radio button is checked; the package name is
 * written to SharedPreferences under [WebViewUtil.PREF_WEBVIEW_IMPL] by
 * [commitSelection] when the dialog's OK is pressed. Writing it on the row
 * press itself meant Back/cancel still applied the pick (the dismiss listener
 * restarts on a changed selection), so there was no way to back out of a
 * mistaken Center press on this keypad-only phone.
 */
class WebViewInstalledAdapter(
    private val context: Context,
    private val recyclerView: RecyclerView,
    private val emptyView: View
) : RecyclerView.Adapter<WebViewInstalledAdapter.ViewHolder>() {

    private val prefs = context.appPrefs

    // Swapped whole on a rescan, never cleared in place: clearing
    // first meant a failure partway through refilling left the
    // picker showing a partial list (or none) while the providers
    // were still installed.
    private var values: List<PackageInfo> = emptyList()

    var selectedWebView: PackageInfo? = null
        private set

    init {
        reloadData()
    }

    /**
     * Rescans installed providers and shows or hides the empty view, returning
     * how many providers were found so Refresh can say so. A row marked but
     * not yet applied stays marked across the rescan; otherwise the saved
     * selection is restored, falling back to the first provider when the
     * saved one is gone (its stale preference is only rewritten on OK).
     */
    fun reloadData(): Int {
        val marked = selectedWebView?.packageName
        // A scan that throws keeps the rows already shown: this
        // adapter is built inside the picker dialog, and the picker
        // is the way out of a broken provider — it must open with
        // the last known list rather than not at all.
        val scanned = runCatching {
            WebViewUtil.reloadProviderList(context)
            WebViewUtil.availableProviders.values.toList()
        }.getOrNull()
        if (scanned != null) {
            values = scanned
        }

        val saved = prefs.prefString(
            WebViewUtil.PREF_WEBVIEW_IMPL,
            WebViewUtil.defaultProvider?.packageName.orEmpty()
        )
        selectedWebView = values.firstOrNull { it.packageName == marked }
            ?: values.firstOrNull { it.packageName == saved }
            ?: values.firstOrNull()

        runCatching {
            emptyView.visibility = if (values.isEmpty()) View.VISIBLE else View.GONE
        }
        runCatching {
            recyclerView.visibility = if (values.isEmpty()) View.GONE else View.VISIBLE
        }
        return values.size
    }

    /**
     * Saves the marked provider; called only from the dialog's OK button.
     *
     * @return false when the save itself threw. Dismissing anyway would
     * restart into the provider already running (the pick never landed)
     * with no word about why, so the dialog stays open for a retry or
     * a Back instead. Nothing marked is nothing to save, not a failure.
     */
    fun commitSelection(): Boolean {
        val info = selectedWebView ?: return true
        // A marked row naming no package has nothing saveable:
        // writing the blank would only be read back at startup as
        // no choice, so refuse it here and let the dialog say the
        // save failed instead of restarting into nothing changed.
        val packageName = info.packageName?.takeIf { it.isNotBlank() } ?: return false
        // Deliberately not prefPutString: its session-only override
        // is for choices applied at once, and this one applies on
        // restart, which would drop the override and silently lose
        // the pick. A failed save must stay a failure the dialog
        // can report, with OK left to retry.
        return try {
            prefs.edit().putString(WebViewUtil.PREF_WEBVIEW_IMPL, packageName).apply()
            true
        } catch (t: Throwable) {
            runCatching { Log.e("WebViewInstalledAdapter", "provider choice save failed", t) }
            false
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_webview_installed, parent, false)
        val holder = ViewHolder(view)
        view.setOnClickListener {
            @Suppress("DEPRECATION")
            val pos = holder.adapterPosition
            val info = values.getOrNull(pos) ?: return@setOnClickListener
            selectedWebView = info
            // The mark has landed; the redraw and the word about it
            // fail alone, so a throw there cannot close the picker
            // over a pick that is already made.
            runCatching { notifyItemRangeChanged(0, values.size) }
            runCatching {
                // The radio moving is easy to miss at 480px wide, and nothing is
                // applied until OK: say which row is marked and how to back out.
                val label = WebViewUtil.label(context, info)
                val message = if (info.packageName == WebViewUtil.currentProvider?.packageName) {
                    context.getString(R.string.webview_already_in_use, label)
                } else {
                    context.getString(R.string.webview_marked_apply, label)
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
        // The whole row is the touch target, not the radio button.
        holder.rdoCheck.isClickable = false
        return holder
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        // A stale position binds nothing rather than closing the
        // picker; the next bind of a real row fills it in. (The
        // Downloader tab already binds this way.)
        val info = values.getOrNull(position) ?: return
        holder.txtName.text = WebViewUtil.label(context, info)
        holder.txtPackage.text = info.packageName.orEmpty()
        // A provider with no readable version name shows its code
        // alone, never the word null.
        @Suppress("DEPRECATION")
        val versionCode = info.versionCode
        holder.txtVersion.text = info.versionName?.takeIf { it.isNotBlank() }
            ?.let { "$it ($versionCode)" } ?: versionCode.toString()
        holder.imgIcon.setImageDrawable(
            runCatching { info.applicationInfo?.let { context.packageManager.getApplicationIcon(it) } }.getOrNull()
        )
        val checked = selectedWebView?.packageName == info.packageName
        holder.rdoCheck.isChecked = checked
        // The row blocks descendant focus, so it carries the whole
        // description itself, marked state included. A description
        // that cannot be built falls back to name and package
        // instead of taking the row (and the picker) down.
        holder.itemView.contentDescription = runCatching {
            context.getString(
                if (checked) R.string.webview_row_marked else R.string.webview_row_unmarked,
                holder.txtName.text, info.packageName, holder.txtVersion.text,
            )
        }.getOrDefault("${holder.txtName.text}, ${info.packageName.orEmpty()}")
    }

    override fun getItemCount(): Int = values.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val txtName: TextView = view.findViewById(R.id.txt_webview_name)
        val txtPackage: TextView = view.findViewById(R.id.txt_webview_package)
        val txtVersion: TextView = view.findViewById(R.id.txt_webview_version)
        val imgIcon: ImageView = view.findViewById(R.id.img_icon)
        val rdoCheck: RadioButton = view.findViewById(R.id.rdo_check)
    }
}
