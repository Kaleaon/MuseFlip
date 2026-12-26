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
        val src = sources[position]
        holder.txtName.text = src.name
        holder.txtSource.text = src.source
        val label = context.getString(if (src.supported) R.string.download else R.string.unsupported)
        holder.btnDownload.text = label
        holder.btnDownload.contentDescription = "${src.name}, $label"
        holder.btnDownload.isEnabled = true
        holder.btnDownload.setOnClickListener(
            if (src.supported) {
                src.onDownload
            } else {
                View.OnClickListener {
                    try {
                        Toast.makeText(
                            context,
                            context.getString(R.string.webview_download_unsupported, src.name),
                            Toast.LENGTH_LONG,
                        ).show()
                    } catch (t: Throwable) {
                        // Even the explanation must not crash the picker.
                    }
                }
            }
        )
    }

    override fun getItemCount(): Int = sources.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val txtName: TextView = view.findViewById(R.id.txt_webview_name)
        val txtSource: TextView = view.findViewById(R.id.txt_webview_source)
        val btnDownload: MaterialButton = view.findViewById(R.id.btn_download)
    }
}
