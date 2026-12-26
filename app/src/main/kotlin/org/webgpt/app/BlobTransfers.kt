package org.webgpt.app

import android.os.SystemClock
import android.util.Log

/**
 * Reassembles large downloads that the page sends to the bridge in base64 pieces.
 *
 * The accumulator is bounded because the bridge is callable from web content:
 * without limits, a page could grow memory without end. The caps are the number
 * of concurrent transfers, the size of one chunk, the total size of a transfer,
 * how many pieces it may claim, and an idle timeout that drops abandoned
 * transfers. The piece count matters on its own: empty pieces add nothing to
 * the buffer, so a transfer claiming millions of them could refresh its idle
 * timer piece by piece and hold one of the few transfer places for as long as
 * the page cared to keep sending, and every real export behind it would be
 * refused as one too many. The real sender cuts the base64 into full pieces,
 * so a transfer at the size cap needs only [MAX_TOTAL_CHUNKS] of them, and an
 * empty piece is real only as the sole piece of an empty file.
 *
 * Chunks must arrive in order, starting at 0, and every chunk must agree on
 * how many pieces the transfer has: a count that changes mid-transfer would
 * otherwise finish early and save a short file as if it were whole. The real
 * sender is a synchronous loop in the injected JavaScript, so anything else
 * is a replay or a splice and ends the transfer.
 */
internal class BlobTransfers {

    /** How one chunk landed. [Rejected] is reported to the user once. */
    sealed interface Result {
        /** Accepted, or a trailing piece of a transfer already given up on. */
        object Pending : Result

        /** The transfer is over and nothing was saved; say so, once. */
        object Rejected : Result

        /** The last piece arrived; [payload] is the whole base64 file. */
        data class Complete(val payload: String) : Result
    }

    private class Transfer(var lastAtMs: Long, val expectedTotal: Int) {
        val buffer = StringBuilder()
        var received = 0
    }

    private val lock = Any()
    private val transfers = HashMap<String, Transfer>()

    /**
     * Adds one chunk, without throwing on bad input.
     *
     * [Result.Rejected] comes back exactly once per failed transfer: when a
     * transfer already under way is dropped, or when its first chunk is
     * refused. The sender's loop keeps sending the remaining pieces after a
     * rejection, and those trailing pieces (no transfer, not chunk 0) answer
     * [Result.Pending] so the user is told once, not once per piece.
     */
    fun append(
        name: String?,
        index: Int,
        total: Int,
        data: String?,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Result {
        if (name.isNullOrEmpty() || name.length > MAX_NAME_CHARS) {
            return if (index == 0) reject("bad name") else Result.Pending
        }

        synchronized(lock) {
            transfers.values.removeAll { nowMs - it.lastAtMs > TRANSFER_IDLE_MS }
            val existing = transfers[name]

            val chunk = data
            if (chunk == null || chunk.length > MAX_CHUNK_CHARS ||
                (chunk.isEmpty() && total != 1)
            ) {
                if (existing != null) transfers.remove(name)
                return if (existing != null || index == 0) {
                    reject("bad chunk")
                } else {
                    Result.Pending
                }
            }

            val transfer: Transfer
            if (existing == null) {
                if (index != 0) return Result.Pending
                if (total < 1 || total > MAX_TOTAL_CHUNKS) {
                    return reject("bad chunk count")
                }
                if (transfers.size >= MAX_TRANSFERS) {
                    return reject("too many concurrent transfers")
                }
                transfer = Transfer(nowMs, total)
                transfers[name] = transfer
            } else {
                if (total != existing.expectedTotal || index != existing.received) {
                    transfers.remove(name)
                    return reject("chunk does not fit the transfer")
                }
                transfer = existing
            }

            if (transfer.buffer.length + chunk.length > MAX_B64_CHARS) {
                transfers.remove(name)
                return reject("size cap reached")
            }

            transfer.buffer.append(chunk)
            transfer.received = index + 1
            transfer.lastAtMs = nowMs
            if (index != transfer.expectedTotal - 1) return Result.Pending

            transfers.remove(name)
            return Result.Complete(transfer.buffer.toString())
        }
    }

    private fun reject(reason: String): Result {
        // The word back to the user is the point; a log line that cannot
        // be written must not take the refusal down with it.
        runCatching {
            if (BuildConfig.EXPERIMENTAL) Log.d(TAG, "blob transfer dropped: $reason")
        }
        return Result.Rejected
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG
        const val MAX_NAME_CHARS = 256

        /** Real use is one or two exports at a time. */
        const val MAX_TRANSFERS = 4

        /** The injected JavaScript sends 256 KB pieces. */
        const val MAX_CHUNK_CHARS = 262_144

        /** About 120 MB once decoded. */
        const val MAX_B64_CHARS = 160 * 1000 * 1000

        /**
         * The most pieces a transfer at the size cap can honestly have:
         * every piece but the last arrives full. One more than this is a
         * claim no real sender makes, refused at the first piece instead
         * of being discovered millions of empty pieces later.
         */
        const val MAX_TOTAL_CHUNKS =
            (MAX_B64_CHARS + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS
        const val TRANSFER_IDLE_MS = 60_000L
    }
}
