package org.webgpt.app.webview

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import org.webgpt.app.R

/**
 * RecyclerView adapter for the "Downloader" tab of [WebViewManagerDialog].
 *
 * One row per [WebViewSource]: the source name, a short URL, and a "Download"
 * button that runs the source's `onDownload` callback (which opens the
 * releases page in the browser).
 *
 * An unsupported source keeps an enabled, focusable button labelled
 * "Unsupported": a disabled button cannot take D-pad focus, so on a keypad
 * phone the row was skipped entirely and Center could never ask why.
 * Pressing it now explains instead of doing nothing.
 */
class WebViewDownloaderAdapter(
    private val context: Context,
    private val sources: Array<WebViewSource>
) : RecyclerView.Adapter<WebViewDownloaderAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_webview_download, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        // A stale position binds nothing rather than closing the
        // picker; the next bind of a real row fills it in. The row
        // is cleared first, though: a recycled row left as it was
        // would still show the earlier source and its button would
        // still open that source's download.
        val src = sources.getOrNull(position)
        if (src == null) {
            clearRow(holder)
            return
        }
        try {
            bindRow(holder, src)
        } catch (t: Throwable) {
            // A row that cannot be filled in fully is cleared
            // rather than left half-bound over the earlier source.
            clearRow(holder)
        }
    }

    private fun bindRow(holder: ViewHolder, src: WebViewSource) {
        val displayName = src.name.takeIf { it.isNotBlank() } ?: runCatching {
            context.getString(R.string.webview_unnamed)
        }.getOrDefault("WebView provider")
        holder.txtName.text = displayName
        holder.txtSource.text = src.source.takeIf { it.isNotBlank() } ?: ""
        val label = runCatching {
            context.getString(if (src.supported) R.string.download else R.string.unsupported)
        }.getOrDefault(if (src.supported) "Download" else "Unsupported")
        holder.btnDownload.text = label
        holder.btnDownload.contentDescription = "$displayName, $label"
        holder.btnDownload.isEnabled = true
        holder.btnDownload.setOnClickListener(
            if (src.supported) {
                View.OnClickListener { view ->
                    // The download press opens a browser page; even
                    // a callback that throws must leave the picker up.
                    runCatching { src.onDownload.onClick(view) }
                }
            } else {
                View.OnClickListener {
                    try {
                        Toast.makeText(
                            context,
                            context.getString(R.string.webview_download_unsupported, displayName),
                            Toast.LENGTH_LONG,
                        ).show()
                    } catch (t: Throwable) {
                        // Even the explanation must not crash the picker.
                    }
                }
            }
        )
    }

    /** Empties a row and takes its press away; each step stands alone. */
    private fun clearRow(holder: ViewHolder) {
        runCatching { holder.txtName.text = "" }
        runCatching { holder.txtSource.text = "" }
        runCatching { holder.btnDownload.text = "" }
        runCatching { holder.btnDownload.contentDescription = null }
        runCatching { holder.btnDownload.setOnClickListener(null) }
        runCatching { holder.btnDownload.isEnabled = false }
    }

    override fun getItemCount(): Int = sources.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val txtName: TextView = view.findViewById(R.id.txt_webview_name)
        val txtSource: TextView = view.findViewById(R.id.txt_webview_source)
        val btnDownload: MaterialButton = view.findViewById(R.id.btn_download)
    }
}
