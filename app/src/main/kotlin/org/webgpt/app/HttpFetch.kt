package org.webgpt.app

import android.util.Base64
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Opens [url] for a native download or image fetch, following
 * redirects by hand, and returns the final response for the
 * caller to judge (callers accept a whole-body status only,
 * see [isWholeBodyStatus]).
 *
 * HttpURLConnection's own redirect following stops at a protocol
 * change, and the callers used to accept any 2xx or 3xx answer —
 * so an http-to-https upgrade (or any other redirect it would not
 * follow) saved the redirect page itself as the downloaded file
 * or image. Following by hand also fixes the cookie leak in the
 * automatic path: it resends the Cookie header to whatever host
 * the redirect names, handing the Muse session cookies to a
 * storage or CDN host that never asked for them. Here [cookies]
 * go only to the host they were read for; a redirect elsewhere
 * travels without them, as a browser would send it.
 *
 * A redirect that must not be followed — past the hop cap, to a
 * non-web scheme, or an https-to-http downgrade — is returned
 * as the 3xx response it is, so the caller's status check
 * refuses it out loud instead of saving its body.
 */
internal fun openHttpFollowingRedirects(
    url: String,
    userAgent: String,
    cookies: String?,
    accept: String,
    referer: String? = SiteConfig.HOME_URL,
): HttpURLConnection {
    val clean = url.trim()
    val scheme = clean.substringBefore(':', "").lowercase(Locale.ROOT)
    require(scheme == "http" || scheme == "https") {
        "unsupported link (${scheme.ifEmpty { "no scheme" }})"
    }
    var current = URL(clean)
    val cookieHost = current.host.lowercase(Locale.ROOT)
    var redirects = 0
    while (true) {
        val connection = (current.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgent)
            if (!cookies.isNullOrEmpty() &&
                current.host.lowercase(Locale.ROOT) == cookieHost
            ) {
                setRequestProperty("Cookie", cookies)
            }
            // Page downloads name the page they came from; a fetch
            // that is not the page's (the update checker's, say)
            // passes no referer rather than claiming to be Muse.
            if (!referer.isNullOrEmpty()) {
                setRequestProperty("Referer", referer)
            }
            setRequestProperty("Accept", accept)
            // Byte-exact payloads: no transparent gzip around a binary
            // file. A server may still encode anyway; the body is read
            // through [decodedBodyStream], which undoes that instead of
            // saving the encoded bytes under the file's own name.
            setRequestProperty("Accept-Encoding", "identity")
        }
        val code = connection.responseCode
        val location = connection.getHeaderField("Location")?.trim()
        if (code !in REDIRECT_CODES || location.isNullOrEmpty() ||
            redirects >= MAX_REDIRECTS
        ) {
            return connection
        }
        val next = try {
            URL(current, location)
        } catch (t: Throwable) {
            return connection
        }
        if (next.protocol != "http" && next.protocol != "https") {
            return connection
        }
        // Never let a redirect talk an https fetch down to plain
        // http; the caller refuses the 3xx instead.
        if (current.protocol == "https" && next.protocol == "http") {
            return connection
        }
        connection.disconnect()
        current = next
        redirects++
    }
}

/**
 * Whether [code] answers a GET with the whole representation.
 *
 * Only 200 and 203 do. The rest of the 2xx family describes
 * something else: 201 and 202 are status answers about a
 * request, 204 and 205 carry no body at all (callers word
 * those as empty), 206 is one range of the file, and 226 is a
 * delta against a copy the phone does not hold. Accepting any
 * 2xx saved those bodies under the file's own name — worst,
 * a 206 slice, whose Content-Length honestly matches the
 * slice, so the truncation check passed and a piece of the
 * file was reported as the whole download, image or update.
 */
internal fun isWholeBodyStatus(code: Int): Boolean =
    code == 200 || code == 203

/**
 * Whether the response declares itself one range of a larger
 * body. A Content-Range header belongs on a 206; beside a
 * whole-body status it means the bytes are a piece wearing a
 * whole answer's clothes, and Content-Length will match the
 * piece, so no length check downstream can catch it.
 */
internal fun HttpURLConnection.declaresPartialBody(): Boolean =
    !getHeaderField("Content-Range").isNullOrBlank()

/**
 * The response body with any content encoding undone, ready to save.
 *
 * The fetch asks for identity encoding, but a server (or a CDN in
 * front of it) may gzip anyway. Because the request named an
 * encoding itself, HttpURLConnection does no transparent decoding,
 * so reading the raw stream would save gzip bytes as the .pdf or
 * .png and report success. Gzip is undone here — a layer or two of
 * it, since the header may list it twice — and any other encoding
 * (brotli, deflate) is refused out loud: saving bytes this app
 * cannot decode under the file's own name is worse than failing
 * the download with a reason. Callers count and cap the decoded
 * bytes, so an encoding that expands without end still meets the
 * same size ceiling as a plain body.
 */
internal fun HttpURLConnection.decodedBodyStream(): InputStream {
    val encodings = contentEncodingTokens()
    if (encodings.isEmpty()) return inputStream
    if (encodings.size > MAX_ENCODING_LAYERS || encodings.any { it != "gzip" }) {
        throw IOException(
            "unsupported content encoding: " +
                encodings.joinToString(", ").take(MAX_ENCODING_NAME_CHARS)
        )
    }
    var stream: InputStream = inputStream
    repeat(encodings.size) { stream = GZIPInputStream(stream) }
    return stream
}

/** The first bytes of a body, with [stream] rewound to deliver them again. */
internal class PeekedBody(
    val stream: InputStream,
    val prefix: ByteArray,
    val prefixLength: Int,
)

/**
 * Reads the first bytes of this body and rewinds, so the caller can
 * judge what actually arrived before opening a file for it and
 * still copy the whole body from [PeekedBody.stream]. A stream
 * answering a read with zero bytes stalls the worker for good, as
 * in the copy loops, so that is refused here too.
 */
internal fun InputStream.peekBodyPrefix(): PeekedBody {
    val buffered = BufferedInputStream(this, BODY_PREFIX_BYTES * 2)
    buffered.mark(BODY_PREFIX_BYTES * 2)
    val prefix = ByteArray(BODY_PREFIX_BYTES)
    var length = 0
    while (length < prefix.size) {
        val read = buffered.read(prefix, length, prefix.size - length)
        if (read < 0) break
        if (read == 0) throw IOException("download stalled")
        length += read
    }
    buffered.reset()
    return PeekedBody(buffered, prefix, length)
}

/**
 * Whether a body opening as a web page ([looksLikeWebPage])
 * should be refused under [declaredMime]. An expired or
 * signed-out link often answers 200 with a sign-in page, and
 * not only under a generic binary type or no type at all: a
 * storage host or proxy can dress that page in the file's own
 * type — application/pdf, image/png — and a check that trusts
 * a specific label saves the page under the file's or
 * picture's name. Only types whose honest bytes can open
 * like a page are exempt, in the body below.
 */
internal fun webPageCheckApplies(
    declaredMime: String?,
    htmlNamed: Boolean = false,
): Boolean {
    // A download that is itself a page may open like one.
    if (htmlNamed) return false
    val type = declaredMime ?: return true
    // Words can legitimately open with a tag (a text file
    // quoting markup), and an XML body — an SVG picture, an
    // XHTML page — can carry page tags of its own. Those
    // declared types are taken at their word.
    if (type.startsWith("text/") || type == "image/svg+xml" ||
        type == "application/xml" || type.endsWith("+xml")
    ) {
        return false
    }
    // Everything else — no type, the generic binary type, or a
    // specific binary or picture type such as application/pdf
    // or image/png — cannot honestly open as a web page. A
    // sign-in page wearing that type is still a sign-in page,
    // so the bytes decide instead of the label.
    return true
}

/**
 * Whether the first bytes of a body are a web page, whatever
 * type the server claimed. Only a page's own opening counts —
 * a doctype or an html/head/body tag at the start, past a
 * byte-order mark and blank space, or after an XML
 * declaration or a comment — so a text file that merely
 * mentions a tag further in, an SVG, or a JSON answer is not
 * mistaken for one.
 */
internal fun looksLikeWebPage(prefix: ByteArray, length: Int): Boolean {
    var start = 0
    if (length >= 3 &&
        prefix[0] == 0xEF.toByte() && prefix[1] == 0xBB.toByte() &&
        prefix[2] == 0xBF.toByte()
    ) {
        start = 3
    }
    while (start < length && prefix[start].isPageBlank()) start++
    if (matchesAscii(prefix, start, length, "<!--") ||
        matchesAscii(prefix, start, length, "<?xml")
    ) {
        // A comment or XML declaration can precede the page itself;
        // the page tag then sits somewhere in the prefix, not at
        // its start.
        return WEB_PAGE_TAGS.any { tag ->
            (start until length).any { matchesTag(prefix, it, length, tag) }
        }
    }
    if (matchesTag(prefix, start, length, "<!doctype html")) return true
    return WEB_PAGE_TAGS.any { matchesTag(prefix, start, length, it) }
}

private val WEB_PAGE_TAGS = listOf("<html", "<head", "<body")

private fun Byte.isPageBlank(): Boolean =
    this == ' '.code.toByte() || this == '\t'.code.toByte() ||
        this == '\r'.code.toByte() || this == '\n'.code.toByte() ||
        this == 0x0C.toByte()

/** [word] at [at] in [prefix], ASCII case-insensitively. */
private fun matchesAscii(prefix: ByteArray, at: Int, length: Int, word: String): Boolean {
    if (at + word.length > length) return false
    for (i in word.indices) {
        val byte = prefix[at + i].toInt() and 0xFF
        val lowered = if (byte in 'A'.code..'Z'.code) byte + 32 else byte
        if (lowered != word[i].code) return false
    }
    return true
}

/**
 * [tag] at [at], ended like a tag: blank space, a slash, the
 * closing bracket, or the end of the prefix. A longer name that
 * merely starts the same way ("<header", "<bodyguard") is a
 * different element, not the page opening.
 */
private fun matchesTag(prefix: ByteArray, at: Int, length: Int, tag: String): Boolean {
    if (!matchesAscii(prefix, at, length, tag)) return false
    val after = at + tag.length
    if (after >= length) return true
    val byte = prefix[after]
    return byte.isPageBlank() || byte == '>'.code.toByte() ||
        byte == '/'.code.toByte()
}

/**
 * The image kind the first bytes actually are, or null when they
 * name none this app knows. Only a format's own opening counts —
 * the PNG, JPEG, GIF, WebP, BMP, TIFF, icon, AVIF/HEIF, JPEG XL
 * and JPEG 2000 signatures, and an SVG's own opening tag — so an
 * error body that merely mentions a format further in is not
 * mistaken for one.
 */
internal fun sniffImageMime(prefix: ByteArray, length: Int): String? {
    for ((mime, signatures) in IMAGE_SIGNATURES) {
        if (signatures.any { signatureMatches(prefix, length, it) }) return mime
    }
    // A DXF drawing is named with a picture type, like a
    // DWG one, but its text opening is pairs of lines, not
    // a signature, so it is judged by its pairs below.
    if (dxfVerdict(prefix, length) == DXF_YES) return "image/vnd.dxf"
    if (looksLikeSvg(prefix, length)) return "image/svg+xml"
    return null
}

/**
 * The image type to share or save [declaredMime]'s body under,
 * judged by its first bytes, or null when the bytes refuse the
 * name they were given.
 *
 * The declared type is the server's word, and it can be wrong
 * both ways: a JPEG served under the generic binary type was
 * saved and shared as a .png, which some receiving apps refuse
 * to open, and a JSON error dressed as image/png passed every
 * declared-type check and was saved under a picture name. So
 * bytes that name a known image kind win over the label, and a
 * body declared as a kind whose signature this app knows, but
 * whose opening is not that signature (nor the start of one,
 * for a body too short to hold it whole), is refused instead
 * of relabelled. A declared kind with no signature here — an
 * SVG's text, a newer format — is taken at its word, as is a
 * generic body whose bytes name nothing known: those still
 * land under the plain .png name they always did.
 */
internal fun resolveImageMime(
    declaredMime: String?,
    prefix: ByteArray,
    length: Int,
): String? {
    sniffImageMime(prefix, length)?.let { return it }
    // Bytes naming a known non-picture kind are not a picture
    // under any label, even a picture type whose own
    // signature this app does not know.
    if (sniffFileMime(prefix, length) != null) return null
    val declared = declaredMime?.let { IMAGE_MIME_ALIASES[it] ?: it }
    if (declared == "image/vnd.dxf") {
        // Judged by its pairs, not a signature, so the
        // signature table below cannot speak for it: a
        // body that is not a drawing, nor the start of
        // one, is refused under its claimed name.
        return if (dxfVerdict(prefix, length) == DXF_COULD_BE) {
            declared
        } else {
            null
        }
    }
    if (declared != null && declared in IMAGE_SIGNATURES) {
        val couldBeStart = IMAGE_SIGNATURES.getValue(declared).any { signature ->
            length < signature.size &&
                signatureStartMatches(prefix, length, signature)
        }
        return if (couldBeStart) declared else null
    }
    if (declared != null && declared.startsWith("image/")) return declared
    return "image/png"
}

/** How the first bytes of a file judged its label. */
internal sealed interface FileBytesVerdict {
    /** Save or share it under [mime], which the bytes may have corrected. */
    data class Accepted(val mime: String) : FileBytesVerdict

    /** A web page wearing a file's or picture's name; refuse it. */
    object WebPage : FileBytesVerdict

    /** Bytes that are not the claimed picture at all; refuse them. */
    object NotImage : FileBytesVerdict

    /** Bytes that are not the claimed file kind at all; refuse them. */
    object WrongKind : FileBytesVerdict
}

/**
 * Judges a file by its first bytes against the type it was
 * given, whether the page handed it over — a blob or data-URL
 * download, a share-file payload — or a server sent it as a
 * plain download. Those paths trusted the named type, so a
 * sign-in page handed over as a PDF was saved under the
 * export's name, and a JPEG whose type said PNG was shared or
 * saved as a .png some receiving apps refuse to open. A page
 * opening under a label whose honest bytes cannot open like
 * one is refused (a page that is itself the download, named
 * .html, is not), a claimed picture is resolved by its
 * signature, and a generic body whose bytes name a known
 * picture takes that kind. A claimed file kind whose opening
 * this app knows — a PDF, a zip-family document, an archive
 * or package, a database, a program, a data file, a design
 * file, a disk image, an ebook, a scientific or capture
 * file, a calendar or contact file, a map or route file,
 * a streaming or score file, a torrent file, a certificate or key file, a feed
 * file, a subtitle
 * or playlist file, a tracker or chiptune file, a font, a
 * sound or a video —
 * is judged the same way: bytes naming
 * a different known kind take that kind instead, and bytes
 * naming nothing known (an error answer dressed as the
 * export) are refused rather than saved under its name.
 * Any other declared type is taken at its word, as before.
 */
internal fun judgeFileBytes(
    declaredMime: String?,
    htmlNamed: Boolean,
    prefix: ByteArray,
    length: Int,
): FileBytesVerdict {
    if (declaredMime == "text/html" && !htmlNamed) {
        return FileBytesVerdict.WebPage
    }
    // A known XML root is not a page, whatever tags its
    // body carries -- an outline file's own head element
    // is not a page's -- so it outranks the page check.
    if (sniffXmlKindMime(prefix, length) == null &&
        webPageCheckApplies(declaredMime, htmlNamed) &&
        looksLikeWebPage(prefix, length)
    ) {
        return FileBytesVerdict.WebPage
    }
    if (declaredMime != null && declaredMime.startsWith("image/")) {
        val resolved = resolveImageMime(declaredMime, prefix, length)
            ?: return FileBytesVerdict.NotImage
        return FileBytesVerdict.Accepted(resolved)
    }
    val declaredKind = declaredMime?.let { FILE_KIND_GROUPS[it] }
    if (declaredMime != null && declaredKind != null) {
        // A picture signature at the very start outranks a
        // file kind named further in, as a PNG text chunk
        // mentioning a PDF header is still a PNG.
        val sniffed = sniffImageMime(prefix, length)
            ?: sniffFileMime(prefix, length)
        if (sniffed == "application/x-elf" &&
            declaredKind == "application/vnd.appimage" &&
            couldBeFileKindStart(declaredKind, prefix, length)
        ) {
            // A portable Linux app extends the program
            // opening, so a body too short to hold its mark
            // whole is claimed by that opening first; the
            // claimed name stands while the bytes could
            // still be the app's start.
            return FileBytesVerdict.Accepted(declaredMime)
        }
        if (sniffed == "application/postscript" &&
            declaredKind == "application/x-font-type1" &&
            couldBeFileKindStart(declaredKind, prefix, length)
        ) {
            // A Type 1 font extends the PostScript opening,
            // so a body too short to hold its font header
            // whole is claimed by that opening first; the
            // claimed name stands while the bytes could
            // still be the font's start.
            return FileBytesVerdict.Accepted(declaredMime)
        }
        if (sniffed != null) {
            // The same family keeps the declared name: a Word
            // document is a zip inside, and renaming it .zip
            // would lose the kind the person asked for. Bytes
            // naming another family altogether take that kind.
            return FileBytesVerdict.Accepted(
                if (FILE_KIND_GROUPS[sniffed] == declaredKind) {
                    declaredMime
                } else {
                    sniffed
                }
            )
        }
        return if (couldBeFileKindStart(declaredKind, prefix, length)) {
            FileBytesVerdict.Accepted(declaredMime)
        } else {
            FileBytesVerdict.WrongKind
        }
    }
    if (declaredMime == null || declaredMime == FileNames.DEFAULT_MIME) {
        (sniffImageMime(prefix, length) ?: sniffFileMime(prefix, length))
            ?.let { return FileBytesVerdict.Accepted(it) }
        return FileBytesVerdict.Accepted(
            declaredMime ?: FileNames.DEFAULT_MIME
        )
    }
    return FileBytesVerdict.Accepted(declaredMime)
}

/**
 * The file kind the first bytes actually are, or null when
 * they name none this app knows. Only a format's own opening
 * counts — the PDF header (which readers accept a little way
 * into the body, past leading junk), the zip, gzip, bzip2, xz,
 * zstd, lz4, 7z, RAR and legacy Office signatures, the tar
 * header, and the font, sound and video openings — so an
 * error body that merely mentions a format further in is not
 * mistaken for one.
 */
internal fun sniffFileMime(prefix: ByteArray, length: Int): String? {
    for ((mime, signatures) in FILE_SIGNATURES) {
        if (signatures.any { signatureMatches(prefix, length, it) }) return mime
    }
    if (looksLikeMp3(prefix, length)) return "audio/mpeg"
    if (looksLikeAac(prefix, length)) return "audio/aac"
    if (looksLikeAc3(prefix, length)) return "audio/ac3"
    // A tar before the PDF header, for the same reason the
    // zip comes first: its first stored file can carry that
    // header inside the prefix, and the archive is the kind.
    if (looksLikeTar(prefix, length)) return "application/x-tar"
    // A Mobipocket book before the PDF header likewise: its
    // name sits at a fixed offset in the Palm database
    // header, and the book's own opening records can carry
    // that header inside the prefix.
    if (looksLikeMobi(prefix, length)) {
        return "application/x-mobipocket-ebook"
    }
    // A medical image and a brain scan before the PDF header
    // likewise: both name themselves at a fixed offset past
    // a header of their own, and that header can carry the
    // PDF words inside the prefix.
    if (looksLikeDicom(prefix, length)) return "application/dicom"
    if (looksLikeNifti(prefix, length)) return "application/x-nifti"
    // A calendar and a contact card before the PDF header
    // likewise: both are plain text naming themselves in
    // their first line, and a later line can carry that
    // header inside the prefix.
    if (looksLikeICalendar(prefix, length)) return "text/calendar"
    if (looksLikeVCard(prefix, length)) return "text/vcard"
    // A certificate or key file before the PDF header
    // likewise: its first line names the kind, and a header
    // line under it can carry that header inside the prefix.
    if (looksLikePem(prefix, length)) return "application/x-pem-file"
    // Subtitles and a playlist before the PDF header for the
    // same reason: each is plain text naming itself in its
    // first line, and a later line can carry that header
    // inside the prefix.
    if (looksLikeWebVtt(prefix, length)) return "text/vtt"
    if (looksLikeAss(prefix, length)) return "text/x-ssa"
    if (looksLikeM3u(prefix, length)) return "audio/x-mpegurl"
    // A tracker module of the Scream Tracker kind before the
    // PDF header likewise: its name sits past its own title,
    // and that title can carry the header inside the prefix.
    if (looksLikeS3m(prefix, length)) return "audio/x-s3m"
    // An ACE or LHA archive before the PDF header likewise:
    // each names itself past its own header fields, and those
    // fields can carry the header inside the prefix.
    if (looksLikeAce(prefix, length)) {
        return "application/x-ace-compressed"
    }
    if (looksLikeLha(prefix, length)) {
        return "application/x-lzh-compressed"
    }
    // A transport-stream video before the PDF header
    // likewise: its packets can carry that header inside
    // the prefix, and the stream is the kind.
    if (looksLikeMpegTs(prefix, length)) return "video/mp2t"
    // A map, route, feed, scene, streaming or score file
    // before the PDF header
    // likewise: its root element or top-level type names
    // it near the start, and its text can carry that
    // header inside the prefix. The zipped map kind shares
    // the zip opening above and keeps its declared name
    // in the groups below.
    sniffXmlKindMime(prefix, length)?.let { return it }
    // A glTF scene in its JSON spelling likewise: its
    // asset entry names the kind near the start, and its
    // text can carry that header inside the prefix.
    if (gltfVerdict(prefix, length) == GLTF_YES) {
        return "model/gltf+json"
    }
    // A torrent file before the PDF header likewise: its
    // announce address, comment or file names can carry
    // that header inside the prefix, and the torrent is
    // the kind.
    if (torrentVerdict(prefix, length) == TORRENT_YES) {
        return "application/x-bittorrent"
    }
    // The PDF header last: it is the one opening allowed to
    // sit past leading junk, so a zip holding a stored PDF
    // near its start must be claimed by its own signature
    // first, not by the header inside it.
    if ((0 until length).any { matchesAscii(prefix, it, length, PDF_HEADER) }) {
        return "application/pdf"
    }
    return null
}

/**
 * Whether a body too short to hold its claimed kind's whole
 * opening could still be that kind's start, as a short
 * picture body can. A PDF header cut off mid-word counts,
 * since the header may also sit past leading junk.
 */
private fun couldBeFileKindStart(
    kind: String,
    prefix: ByteArray,
    length: Int,
): Boolean {
    if (length == 0) return false
    if (kind == "pdf") {
        // A whole body that is the header's start, or a header
        // beginning in the prefix's last bytes and running
        // past what was read. A lone trailing percent sign is
        // not enough of a header to claim.
        if (length < PDF_HEADER.length) {
            return matchesAscii(
                prefix, 0, length, PDF_HEADER.substring(0, length),
            )
        }
        return (length - PDF_HEADER.length + 1 until length - 1).any { at ->
            val tail = length - at
            matchesAscii(
                prefix, at, length, PDF_HEADER.substring(0, tail),
            )
        }
    }
    if (kind == "mp3") return length < 3 && looksLikeMp3Start(prefix, length)
    if (kind == "aac") return length < 3 && looksLikeAacStart(prefix, length)
    if (kind == "ac3") return length < 5 && looksLikeAc3Start(prefix, length)
    // A tar's first block is 512 bytes, so a body shorter
    // than that is not one cut short, and a longer body has
    // already had its whole header judged above.
    if (kind == "application/x-tar") return false
    // A Mobipocket book's name sits sixty bytes in, so a
    // body cut off inside the name itself is the only short
    // start that can be told from anything else; a shorter
    // body is a header fragment, not a book.
    if (kind == "application/x-mobipocket-ebook") {
        return length in 61..67 && matchesAscii(
            prefix, 60, length,
            "bookmobi".substring(0, length - 60),
        )
    }
    // A medical image names itself after a 128-byte preamble
    // of its own, so a body cut off inside that name is the
    // only short start that can be told from anything else.
    if (kind == "application/dicom") {
        return length in 129..131 && matchesAscii(
            prefix, 128, length,
            "dicm".substring(0, length - 128),
        )
    }
    // A brain scan's name sits 344 bytes in, past a header
    // whose first word is that header's own size; both must
    // agree, and a body cut off inside the name is the only
    // short start that can be told from anything else. The
    // newer kind names itself near the start instead, so it
    // has no short start this can judge.
    if (kind == "application/x-nifti") {
        return length in 345..347 && niftiHeaderSizeMatches(prefix, length) &&
            listOf("n+1", "ni1").any { name ->
                matchesAscii(
                    prefix, 344, length,
                    name.substring(0, length - 344),
                )
            }
    }
    // A calendar or contact card cut off inside its first
    // line still names itself as far as it goes, byte-order
    // mark and all; a body that is only that mark names
    // nothing yet.
    if (kind == "text/calendar") {
        return couldBeTextKindStart(prefix, length, "begin:vcalendar")
    }
    if (kind == "text/vcard") {
        return couldBeTextKindStart(prefix, length, "begin:vcard")
    }
    // A certificate or key file cut off inside its first
    // line still names itself as far as it goes, the same
    // way; a body that is only a byte-order mark, or whose
    // first line is already another opening, does not.
    if (kind == "application/x-pem-file") {
        return couldBePemStart(prefix, length)
    }
    // A subtitle or playlist cut off inside its first line
    // still names itself as far as it goes, the same way.
    if (kind == "text/vtt") {
        return couldBeTextKindStart(prefix, length, "webvtt")
    }
    if (kind == "text/x-ssa") {
        return couldBeTextKindStart(prefix, length, "[script info]")
    }
    if (kind == "audio/x-mpegurl") {
        return couldBeTextKindStart(prefix, length, "#extm3u")
    }
    // A Scream Tracker module names itself forty-four bytes
    // in, past its title, so a body cut off inside that name
    // is the only short start that can be told from anything
    // else; a shorter body is a title fragment, not a module.
    if (kind == "audio/x-s3m") {
        return length in 45..47 && matchesAscii(
            prefix, 44, length,
            "scrm".substring(0, length - 44),
        )
    }
    // An ACE archive names itself seven bytes in, past its
    // header fields, so a body cut off inside that name is
    // the only short start that can be told from anything
    // else; a shorter body is a header fragment, not one.
    if (kind == "application/x-ace-compressed") {
        return length in 8..13 && matchesAscii(
            prefix, 7, length,
            "**ace**".substring(0, length - 7),
        )
    }
    // An LHA archive names its method two bytes in, past a
    // header size and checksum that say nothing on their
    // own, so a body cut off inside that method name still
    // counts once the dash and a family letter have arrived;
    // a lone dash names nothing yet.
    if (kind == "application/x-lzh-compressed") {
        return length in 4..6 && (2 until length).all { at ->
            lhaMethodByteMatches(at, prefix[at].toInt() and 0xFF)
        }
    }
    // A transport stream too short to hold three packets
    // still counts when every packet start it does hold
    // syncs the same way; one cut off before its first
    // sync byte has arrived names nothing yet.
    if (kind == "video/mp2t") {
        return couldBeMpegTsStart(prefix, length)
    }
    // A map, route, feed, scene, streaming or score file
    // cut off inside its
    // declaration, its root element's name, or before its
    // top-level type has arrived still names itself as far
    // as it goes; a body whose root or type is already
    // another kind, or that is not markup or an object at
    // all, does not.
    if (kind in XML_KIND_ROOTS || kind == "application/geo+json") {
        return couldBeXmlKindStart(kind, prefix, length)
    }
    // A glTF scene cut off before its asset entry, or
    // inside that entry before its version, still names
    // itself as far as it goes; a top level or asset entry
    // that closes without one, or an opening that is no
    // object at all, does not.
    if (kind == "model/gltf+json") {
        return gltfVerdict(prefix, length) == GLTF_COULD_BE
    }
    // A torrent file cut off before its info dictionary
    // has arrived -- a long announce list or comment can
    // push it past what was read -- still names itself as
    // far as it goes; a dictionary that closes without
    // one, or whose info is no dictionary, does not.
    if (kind == "application/x-bittorrent") {
        return torrentVerdict(prefix, length) == TORRENT_COULD_BE
    }
    // A DXF drawing cut off inside its binary sentinel,
    // a comment pair, or the section opening that follows
    // still names itself as far as it goes; a first pair
    // that is neither a comment nor that opening does not.
    if (kind == "image/vnd.dxf") {
        return dxfVerdict(prefix, length) == DXF_COULD_BE
    }
    val signatures = FILE_SIGNATURES[kind] ?: return false
    return signatures.any { signature ->
        length < signature.size &&
            signatureStartMatches(prefix, length, signature)
    }
}

/** An MP3 opening: an ID3 tag, or a frame header that parses. */
private fun looksLikeMp3(prefix: ByteArray, length: Int): Boolean {
    if (matchesAscii(prefix, 0, length, "id3")) return true
    if (length < 3) return false
    val second = prefix[1].toInt() and 0xFF
    val third = prefix[2].toInt() and 0xFF
    // Frame sync, a real layer, and bitrate and sampling
    // indexes that are not the reserved values — a bare
    // eleven-bit sync is common enough in other binary data
    // that claiming it would misname generic downloads.
    return (prefix[0].toInt() and 0xFF) == 0xFF &&
        second and 0xE0 == 0xE0 &&
        second and 0x06 != 0 &&
        third and 0xF0 != 0xF0 &&
        third and 0x0C != 0x0C
}

/** The first bytes of an ID3 tag or an MP3 frame header. */
private fun looksLikeMp3Start(prefix: ByteArray, length: Int): Boolean {
    if (length == 0) return false
    val first = prefix[0].toInt() and 0xFF
    if (length == 1) return first == 0xFF || first == 'I'.code
    val second = prefix[1].toInt() and 0xFF
    return (first == 0xFF && second and 0xE0 == 0xE0 && second and 0x06 != 0) ||
        (first == 'I'.code && second == 'D'.code)
}

/**
 * An AAC opening in its ADTS framing: the twelve-bit sync
 * with the layer bits zero — what tells it from an MP3 frame,
 * whose layer is never zero — and a sampling index that is
 * not the reserved value. A bare sync alone is common enough
 * in other binary data that claiming it would misname generic
 * downloads, as with MP3.
 */
private fun looksLikeAac(prefix: ByteArray, length: Int): Boolean {
    if (length < 3) return false
    val second = prefix[1].toInt() and 0xFF
    val third = prefix[2].toInt() and 0xFF
    return (prefix[0].toInt() and 0xFF) == 0xFF &&
        (second == 0xF1 || second == 0xF9) &&
        third and 0x3C != 0x3C
}

/** The first bytes of an ADTS header. */
private fun looksLikeAacStart(prefix: ByteArray, length: Int): Boolean {
    if (length == 0) return false
    if ((prefix[0].toInt() and 0xFF) != 0xFF) return false
    if (length == 1) return true
    val second = prefix[1].toInt() and 0xFF
    return second == 0xF1 || second == 0xF9
}

/**
 * A Dolby Digital opening: the sync word, then past its
 * checksum a sample-rate code that is not the reserved one
 * and a frame-size code in range. A bare sync word alone is
 * common enough in other binary data that claiming it would
 * misname generic downloads, as with MP3 and AAC.
 */
private fun looksLikeAc3(prefix: ByteArray, length: Int): Boolean {
    if (length < 5) return false
    if ((prefix[0].toInt() and 0xFF) != 0x0B ||
        (prefix[1].toInt() and 0xFF) != 0x77
    ) {
        return false
    }
    val fifth = prefix[4].toInt() and 0xFF
    return fifth shr 6 != 3 && fifth and 0x3F <= 37
}

/** The first bytes of a Dolby Digital frame. */
private fun looksLikeAc3Start(prefix: ByteArray, length: Int): Boolean {
    if (length == 0) return false
    if ((prefix[0].toInt() and 0xFF) != 0x0B) return false
    return length == 1 || (prefix[1].toInt() and 0xFF) == 0x77
}

/**
 * A tar opening: the ustar magic at byte 257 (POSIX ends it
 * with a NUL, GNU tar with a space), or, for an archive older
 * than that magic, a first header block whose stored octal
 * checksum matches the block summed with the checksum field
 * counted as spaces. Old writers summed signed bytes, so
 * that sum counts too. The name field must name something:
 * zero blocks alone are an empty archive at best, and a
 * zero-filled error body at worst.
 */
private fun looksLikeTar(prefix: ByteArray, length: Int): Boolean {
    if (length >= 263 && prefix[0] != 0.toByte()) {
        val magic = "ustar"
        val magicMatches = magic.indices.all { i ->
            prefix[257 + i] == magic[i].code.toByte()
        }
        val magicEnd = prefix[262]
        if (magicMatches && (magicEnd == 0.toByte() ||
                magicEnd == ' '.code.toByte())
        ) {
            return true
        }
    }
    if (length < 512 || prefix[0] == 0.toByte()) return false
    var stored = 0
    var digits = 0
    for (i in 148 until 156) {
        val byte = prefix[i].toInt() and 0xFF
        when {
            byte in '0'.code..'7'.code -> {
                stored = stored * 8 + (byte - '0'.code)
                digits++
            }
            byte == ' '.code || byte == 0 -> Unit
            else -> return false
        }
    }
    if (digits == 0) return false
    var unsigned = 0
    var signed = 0
    for (i in 0 until 512) {
        if (i in 148 until 156) {
            unsigned += ' '.code
            signed += ' '.code
        } else {
            unsigned += prefix[i].toInt() and 0xFF
            signed += prefix[i].toInt()
        }
    }
    return stored == unsigned || stored == signed
}

/**
 * A Mobipocket book opening: the Palm database header every
 * such book (the plain kind, and Amazon's AZW and AZW3
 * spellings of it) carries, with its type and creator naming
 * the book sixty bytes in. The first thirty-two bytes are
 * the book's own name, so there is no signature at the very
 * start to match.
 */
private fun looksLikeMobi(prefix: ByteArray, length: Int): Boolean =
    matchesAscii(prefix, 60, length, "bookmobi")

/**
 * A medical image opening: a 128-byte preamble the format
 * leaves to whoever wrote the file, then its own name. An
 * older scan without that preamble stays unjudged under a
 * generic name and is refused under its claimed one, which
 * is the safe side for a download.
 */
private fun looksLikeDicom(prefix: ByteArray, length: Int): Boolean =
    matchesAscii(prefix, 128, length, "dicm")

/**
 * A brain scan opening: the header's own size as its first
 * word, either way round, and its name at the header's end
 * — the single-file kind and the header-of-a-pair kind
 * alike. The newer kind carries a larger header and names
 * itself just past that first word, with the line endings
 * its name is defined with.
 */
private fun looksLikeNifti(prefix: ByteArray, length: Int): Boolean {
    if (niftiHeaderSizeMatches(prefix, length) && length >= 348 &&
        prefix[347] == 0.toByte() &&
        (matchesAscii(prefix, 344, length, "n+1") ||
            matchesAscii(prefix, 344, length, "ni1"))
    ) {
        return true
    }
    if (length < 12) return false
    val size = listOf(0x1C, 0x02, 0x00, 0x00)
    val sizeMatches = signatureStartMatches(prefix, 4, size) ||
        signatureStartMatches(prefix, 4, size.reversed())
    return sizeMatches && matchesAscii(prefix, 4, length, "n+2") &&
        prefix[7] == 0.toByte() &&
        prefix[8] == '\r'.code.toByte() &&
        prefix[9] == '\n'.code.toByte() &&
        prefix[10] == 0x1A.toByte() &&
        prefix[11] == '\n'.code.toByte()
}

/** The 348-byte header size a brain scan opens with, either way round. */
private fun niftiHeaderSizeMatches(prefix: ByteArray, length: Int): Boolean {
    if (length < 4) return false
    val size = listOf(0x5C, 0x01, 0x00, 0x00)
    return signatureStartMatches(prefix, 4, size) ||
        signatureStartMatches(prefix, 4, size.reversed())
}

/**
 * A Scream Tracker module opening: the song's own title
 * first, then the format's name forty-four bytes in, so
 * there is no signature at the very start to match.
 */
private fun looksLikeS3m(prefix: ByteArray, length: Int): Boolean =
    matchesAscii(prefix, 44, length, "scrm")

/**
 * An ACE archive opening: the main header's own name seven
 * bytes in, past its checksum, size, type and flags, so
 * there is no signature at the very start to match. A
 * self-extracting one carries a program stub in front of
 * that header and travels under a program type, not this
 * one, so it stays with the programs rather than guessed
 * at here.
 */
private fun looksLikeAce(prefix: ByteArray, length: Int): Boolean =
    matchesAscii(prefix, 7, length, "**ace**")

/**
 * An LHA archive opening: the first entry's method name two
 * bytes in, past a header size and checksum — a family
 * letter, a kind letter and a level between dashes, as in
 * the stored, compressed and directory methods alike. The
 * shape is judged rather than one spelling, so a method a
 * later writer adds in the same shape is still the archive
 * it claims to be.
 */
private fun looksLikeLha(prefix: ByteArray, length: Int): Boolean =
    length >= 7 && (2..6).all { at ->
        lhaMethodByteMatches(at, prefix[at].toInt() and 0xFF)
    }

/** Whether [byte] can sit at [at] in an LHA method name. */
private fun lhaMethodByteMatches(at: Int, byte: Int): Boolean =
    when (at) {
        2, 6 -> byte == '-'.code
        3 -> byte == 'l'.code || byte == 'p'.code
        4 -> byte == 'h'.code || byte == 'z'.code ||
            byte == 'm'.code
        5 -> byte in '0'.code..'9'.code ||
            byte in 'a'.code..'z'.code
        else -> false
    }

/**
 * A transport-stream video opening: no signature at the
 * start, but a sync byte opening every packet, so three
 * packets syncing at one spacing name the kind — the
 * plain spacing, the camcorder spelling whose packets
 * carry a timestamp in front of the sync, or the
 * broadcast spelling with its error-correction tail. A
 * lone sync byte is common enough in other binary data
 * that claiming it would misname generic downloads, as
 * with MP3; three at a packet spacing, each with a
 * header whose adaptation bits are not the reserved
 * value, are not.
 */
private fun looksLikeMpegTs(prefix: ByteArray, length: Int): Boolean =
    MPEG_TS_LAYOUTS.any { (offset, size) ->
        length > offset + 2 * size + 3 &&
            (0..2).all { packet ->
                mpegTsPacketSyncs(prefix, length, offset + packet * size)
            }
    }

/**
 * Whether a body too short to hold three packets could
 * still be a transport stream's start: some layout whose
 * first sync has arrived and whose every later packet
 * start the body does hold syncs the same way. A body
 * cut off inside the camcorder spelling's timestamp,
 * before any sync, names nothing and is refused under
 * its claimed name, which is the safe side.
 */
private fun couldBeMpegTsStart(prefix: ByteArray, length: Int): Boolean =
    MPEG_TS_LAYOUTS.any { (offset, size) ->
        offset < length &&
            mpegTsPacketSyncs(prefix, length, offset) &&
            generateSequence(offset + size) { it + size }
                .takeWhile { it < length }
                .all { mpegTsPacketSyncs(prefix, length, it) }
    }

/** A sync byte at [at], and no reserved adaptation bits behind it. */
private fun mpegTsPacketSyncs(
    prefix: ByteArray,
    length: Int,
    at: Int,
): Boolean {
    if (at >= length || (prefix[at].toInt() and 0xFF) != 0x47) {
        return false
    }
    // The adaptation-field control sits three bytes into
    // the packet header; zero there is reserved, so a
    // header wearing it is not a packet at all. A body
    // cut off before that byte has nothing to refuse yet.
    return at + 3 >= length ||
        (prefix[at + 3].toInt() and 0x30) != 0
}

/** Where a transport stream's packets start, and how far apart. */
private val MPEG_TS_LAYOUTS = listOf(
    0 to 188,
    4 to 192,
    0 to 204,
)

/**
 * A calendar opening: its first line names the kind, in
 * either case (the format's names are case-insensitive),
 * past a byte-order mark when one is present. The XML and
 * JSON spellings of a calendar open like any other such
 * body and stay unjudged under their own types.
 */
private fun looksLikeICalendar(prefix: ByteArray, length: Int): Boolean =
    matchesTextKindLine(prefix, length, "begin:vcalendar")

/** A contact card opening, judged the same way as a calendar. */
private fun looksLikeVCard(prefix: ByteArray, length: Int): Boolean =
    matchesTextKindLine(prefix, length, "begin:vcard")

/**
 * The labels a certificate or key file's first line can
 * carry between its dashes, in the lower case the text
 * matching folds to. A label outside this list -- an
 * armoured message of another family, say -- is not
 * claimed as this kind, and a claimed one wearing it is
 * refused, which is the safe side for a download. The
 * binary spellings of a certificate or key open with a
 * length, not a name, and stay unjudged under their own
 * types.
 */
private val PEM_LABELS = listOf(
    "certificate",
    "trusted certificate",
    "x509 certificate",
    "attribute certificate",
    "certificate request",
    "new certificate request",
    "x509 crl",
    "crl",
    "private key",
    "encrypted private key",
    "any private key",
    "rsa private key",
    "ec private key",
    "dsa private key",
    "openssh private key",
    "ssh2 encrypted private key",
    "public key",
    "rsa public key",
    "ssh2 public key",
    "dh parameters",
    "x9.42 dh parameters",
    "ec parameters",
    "parameters",
    "cms",
    "pkcs7",
)

/** A certificate or key opening, judged like a calendar. */
private fun looksLikePem(prefix: ByteArray, length: Int): Boolean =
    PEM_LABELS.any { label ->
        matchesTextKindLine(prefix, length, "-----begin $label-----")
    }

/**
 * Whether a body too short to hold a certificate or key
 * file's whole first line could still be that line's
 * start, in either case and past a byte-order mark. A
 * body that is only the mark names nothing.
 */
private fun couldBePemStart(prefix: ByteArray, length: Int): Boolean {
    val start = textKindStart(prefix, length)
    val held = length - start
    if (held <= 0) return false
    val opening = buildString(held) {
        for (at in start until length) {
            val byte = prefix[at].toInt() and 0xFF
            append(
                if (byte in 'A'.code..'Z'.code) {
                    (byte + 32).toChar()
                } else {
                    byte.toChar()
                }
            )
        }
    }
    return PEM_LABELS.any { label ->
        val line = "-----begin $label-----"
        held < line.length && line.startsWith(opening)
    }
}

/**
 * A WebVTT subtitle opening: its first line is the kind's
 * name, alone or followed by a space or tab and whatever
 * the writer put after it, past a byte-order mark when one
 * is present. A plain-text subtitle kind with no such line
 * (SubRip opens with a cue number) stays unjudged under
 * its own type.
 */
private fun looksLikeWebVtt(prefix: ByteArray, length: Int): Boolean =
    matchesTextKindOpening(prefix, length, "webvtt")

/**
 * An ASS/SSA subtitle opening: the script-information
 * section header every such file opens with, past a
 * byte-order mark when one is present. One opening with
 * comment lines before that header stays unjudged under a
 * generic name and is refused under its claimed one, which
 * is the safe side for a download.
 */
private fun looksLikeAss(prefix: ByteArray, length: Int): Boolean =
    matchesTextKindOpening(prefix, length, "[script info]")

/**
 * An extended playlist opening: the header line an HLS or
 * extended M3U playlist opens with, alone or followed by
 * a space or tab and its attributes. A plain playlist of
 * bare paths with no header stays unjudged under a generic
 * name and is refused under its claimed one, the same way.
 */
private fun looksLikeM3u(prefix: ByteArray, length: Int): Boolean =
    matchesTextKindOpening(prefix, length, "#extm3u")

private const val DXF_NO = 0
private const val DXF_YES = 1
private const val DXF_COULD_BE = 2

/** The sentinel a binary DXF drawing opens with, whole. */
private val DXF_BINARY_SENTINEL: List<Int> =
    "AutoCAD Binary DXF".map { it.code } +
        listOf(0x0D, 0x0A, 0x1A, 0x00)

/**
 * A DXF drawing opening, in either encoding. The binary
 * kind opens with its sentinel whole. The text kind is
 * pairs of lines -- a group code, then its value -- and
 * opens with comment pairs (code 999) at most, then the
 * section opening: code 0 naming SECTION, code 2 naming
 * the section. That shape is what tells it from a plain
 * text error answer, whose first lines are no such pairs.
 * A body cut off inside the sentinel, a comment pair or
 * the section opening could still be one; a first pair
 * that is neither a comment nor that opening could not.
 */
private fun dxfVerdict(prefix: ByteArray, length: Int): Int {
    if (length == 0) return DXF_NO
    if (signatureMatches(prefix, length, DXF_BINARY_SENTINEL)) {
        return DXF_YES
    }
    if (length < DXF_BINARY_SENTINEL.size &&
        signatureStartMatches(prefix, length, DXF_BINARY_SENTINEL)
    ) {
        return DXF_COULD_BE
    }
    val start = textKindStart(prefix, length)
    if (start >= length) return DXF_NO
    // The opening lines, each with whether its line ending
    // arrived: a last line without one may still grow.
    val lines = mutableListOf<Pair<String, Boolean>>()
    var at = start
    while (at < length && lines.size < 80) {
        var end = at
        while (end < length && prefix[end] != '\n'.code.toByte()) end++
        val ended = end < length
        var lineEnd = end
        if (lineEnd > at && prefix[lineEnd - 1] == '\r'.code.toByte()) {
            lineEnd--
        }
        val line = buildString(lineEnd - at) {
            for (i in at until lineEnd) {
                append((prefix[i].toInt() and 0xFF).toChar())
            }
        }
        lines += line to ended
        at = end + 1
    }
    var index = 0
    var comments = 0
    while (true) {
        if (index >= lines.size) return DXF_COULD_BE
        val (codeLine, codeEnded) = lines[index]
        val codeText = codeLine.trim(' ', '\t')
        if (codeText.isEmpty() || codeText.any { it !in '0'..'9' }) {
            return if (!codeEnded && codeText.isEmpty()) {
                DXF_COULD_BE
            } else {
                DXF_NO
            }
        }
        if (!codeEnded) {
            // A code line still arriving counts only while
            // it could still become a comment or the
            // section opening's code.
            return if (codeText in setOf("0", "9", "99", "999")) {
                DXF_COULD_BE
            } else {
                DXF_NO
            }
        }
        val code = codeText.toIntOrNull() ?: return DXF_NO
        if (code != 999 && code != 0) return DXF_NO
        if (index + 1 >= lines.size) return DXF_COULD_BE
        val (valueLine, valueEnded) = lines[index + 1]
        val value = valueLine.trim(' ', '\t')
        if (code == 999) {
            comments++
            if (comments > 32) return DXF_NO
            if (!valueEnded) return DXF_COULD_BE
            index += 2
            continue
        }
        if (!value.equals("SECTION", ignoreCase = true)) {
            return if (!valueEnded && value.isNotEmpty() &&
                "SECTION".startsWith(value.uppercase(Locale.ROOT))
            ) {
                DXF_COULD_BE
            } else {
                DXF_NO
            }
        }
        if (!valueEnded) return DXF_COULD_BE
        // The section's own name pair must follow.
        if (index + 2 >= lines.size) return DXF_COULD_BE
        val (nameCodeLine, nameCodeEnded) = lines[index + 2]
        val nameCode = nameCodeLine.trim(' ', '\t')
        if (!nameCodeEnded) {
            return if (nameCode.isEmpty() || nameCode == "2") {
                DXF_COULD_BE
            } else {
                DXF_NO
            }
        }
        if (nameCode != "2") return DXF_NO
        if (index + 3 >= lines.size) return DXF_COULD_BE
        val (nameLine, nameEnded) = lines[index + 3]
        val name = nameLine.trim(' ', '\t')
        if (name.isEmpty() ||
            name.any { it !in 'A'..'Z' && it !in 'a'..'z' &&
                it !in '0'..'9' && it != '_' }
        ) {
            return if (!nameEnded && name.isEmpty()) {
                DXF_COULD_BE
            } else {
                DXF_NO
            }
        }
        return if (nameEnded) DXF_YES else DXF_COULD_BE
    }
}

/**
 * [opening] whole at a text kind's start, ended by its
 * line ending, by the end of what was read, or by a space
 * or tab before whatever follows it on that line — a
 * longer first word that merely starts the same way is a
 * different opening, not this kind.
 */
private fun matchesTextKindOpening(
    prefix: ByteArray,
    length: Int,
    opening: String,
): Boolean {
    val start = textKindStart(prefix, length)
    if (!matchesAscii(prefix, start, length, opening)) return false
    val after = start + opening.length
    if (after >= length) return true
    val byte = prefix[after]
    return byte == '\r'.code.toByte() || byte == '\n'.code.toByte() ||
        byte == ' '.code.toByte() || byte == '\t'.code.toByte()
}

/**
 * [firstLine] whole at a text kind's start, ended by its
 * line ending or by the end of what was read — a longer
 * first line that merely starts the same way is a
 * different opening, not this kind.
 */
private fun matchesTextKindLine(
    prefix: ByteArray,
    length: Int,
    firstLine: String,
): Boolean {
    val start = textKindStart(prefix, length)
    if (!matchesAscii(prefix, start, length, firstLine)) return false
    val after = start + firstLine.length
    return after >= length || prefix[after] == '\r'.code.toByte() ||
        prefix[after] == '\n'.code.toByte()
}

/** Where a text kind's first line starts, past a byte-order mark. */
private fun textKindStart(prefix: ByteArray, length: Int): Int =
    if (length >= 3 && prefix[0] == 0xEF.toByte() &&
        prefix[1] == 0xBB.toByte() && prefix[2] == 0xBF.toByte()
    ) 3 else 0

/**
 * Whether a body too short to hold a text kind's whole
 * first line could still be that line's start, in either
 * case and past a byte-order mark. A body that is only
 * the mark, or a mark cut short, names nothing.
 */
private fun couldBeTextKindStart(
    prefix: ByteArray,
    length: Int,
    firstLine: String,
): Boolean {
    val start = textKindStart(prefix, length)
    val held = length - start
    if (held <= 0 || held >= firstLine.length) return false
    return matchesAscii(prefix, start, length, firstLine.substring(0, held))
}


/**
 * The XML map, route, feed, 3D scene, streaming, score
 * and document kinds, by the root elements that name
 * each: a claimed one whose root is another element is
 * an error answer or another document, not a map, feed,
 * scene, manifest, score or document to hand a reader
 * that would fail on it far from the download. A feed
 * in the older RDF spelling names itself by that root
 * instead, and shares the feed family below so a claimed
 * feed wearing it keeps its declared name; a score names
 * itself by either of its two roots, partwise or
 * timewise, and a text edition by either of its two, a
 * single text or a corpus, under the one kind each.
 * The RDF entry sits before the feed one so a generic
 * body wearing that root still takes its own name.
 */
private val XML_KIND_ROOTS: Map<String, List<String>> = mapOf(
    "application/vnd.google-earth.kml+xml" to listOf("kml"),
    "application/gpx+xml" to listOf("gpx"),
    "application/vnd.garmin.tcx+xml" to
        listOf("trainingcenterdatabase"),
    "application/x-osm+xml" to listOf("osm"),
    "application/rdf+xml" to listOf("rdf"),
    "application/rss+xml" to listOf("rss", "rdf"),
    "application/atom+xml" to listOf("feed"),
    "application/x-opml+xml" to listOf("opml"),
    "model/vnd.collada+xml" to listOf("collada"),
    "model/x3d+xml" to listOf("x3d"),
    "application/dash+xml" to listOf("mpd"),
    "application/ttml+xml" to listOf("tt"),
    "application/smil+xml" to listOf("smil"),
    "application/vnd.recordare.musicxml+xml" to
        listOf("score-partwise", "score-timewise"),
    "application/mathml+xml" to listOf("math"),
    "application/tei+xml" to listOf("tei", "teicorpus"),
    "application/xbrl+xml" to listOf("xbrl"),
    "application/oebps-package+xml" to listOf("package"),
    "application/x-dtbncx+xml" to listOf("ncx"),
    "application/x-fictionbook+xml" to
        listOf("fictionbook"),
    // A stylesheet names itself by either of its two
    // roots, the long spelling or the short one, under
    // the one kind; a service description by its
    // definitions root.
    "application/xslt+xml" to
        listOf("stylesheet", "transform"),
    "application/wsdl+xml" to listOf("definitions"),
    // A query result names itself by its sparql root, a
    // discovery document by its XRD root, and sign-in
    // metadata by either of its two roots, one entity or
    // a bundle of them, under the one kind.
    "application/sparql-results+xml" to listOf("sparql"),
    "application/xrd+xml" to listOf("xrd"),
    "application/samlmetadata+xml" to
        listOf("entitydescriptor", "entitiesdescriptor"),
    // A presence document names itself by its presence
    // root, a contact list by its resource-lists root, a
    // list service by its rls-services root, and a
    // watcher list by its watcherinfo root.
    "application/pidf+xml" to listOf("presence"),
    "application/resource-lists+xml" to
        listOf("resource-lists"),
    "application/rls-services+xml" to
        listOf("rls-services"),
    "application/watcherinfo+xml" to
        listOf("watcherinfo"),
    // A conference-state document names itself by its
    // conference-info root, a dialog-state one by its
    // dialog-info root, a registration-state one by its
    // reginfo root, and a contact-list change notice by
    // its xcap-diff root.
    "application/conference-info+xml" to
        listOf("conference-info"),
    "application/dialog-info+xml" to
        listOf("dialog-info"),
    "application/reginfo+xml" to listOf("reginfo"),
    "application/xcap-diff+xml" to listOf("xcap-diff"),
    // A speech document names itself by its speak root, a
    // speech grammar by its grammar root, a pronunciation
    // lexicon by its lexicon root, and a voice dialog by
    // its vxml root.
    "application/ssml+xml" to listOf("speak"),
    "application/srgs+xml" to listOf("grammar"),
    "application/pls+xml" to listOf("lexicon"),
    "application/voicexml+xml" to listOf("vxml"),
    // An emotion document names itself by its emotionml
    // root, a pen-ink document by its ink root, an
    // interpretation document by its emma root, and a
    // call-control document by its ccxml root.
    "application/emotionml+xml" to listOf("emotionml"),
    "application/inkml+xml" to listOf("ink"),
    "application/emma+xml" to listOf("emma"),
    "application/ccxml+xml" to listOf("ccxml"),
    // A contact-card document names itself by its vcards
    // root, a calendar document by its icalendar root, a
    // download list by its metalink root, and a mount
    // document by its davmount root.
    "application/vcard+xml" to listOf("vcards"),
    "application/calendar+xml" to listOf("icalendar"),
    "application/metalink4+xml" to listOf("metalink"),
    "application/davmount+xml" to listOf("davmount"),
    // A library description names itself by its mods root
    // (or a bundle of them by modscollection), a package
    // description by its mets root, an authority record by
    // its mads root (or a bundle by madscollection), and a
    // systems-biology model by its sbml root.
    "application/mods+xml" to
        listOf("mods", "modscollection"),
    "application/mets+xml" to listOf("mets"),
    "application/mads+xml" to
        listOf("mads", "madscollection"),
    "application/sbml+xml" to listOf("sbml"),
    // A playlist names itself by its playlist root, a
    // preservation record by its premis root, an ontology
    // by its ontology root, and a bookmark list by its
    // xbel root.
    "application/xspf+xml" to listOf("playlist"),
    "application/premis+xml" to listOf("premis"),
    "application/owl+xml" to listOf("ontology"),
    "application/xbel+xml" to listOf("xbel"),
    // A localisation bundle names itself by its xliff
    // root, a translation memory by its tmx root, an
    // archive description by its ead root, and a music
    // encoding by its mei root.
    "application/xliff+xml" to listOf("xliff"),
    "application/tmx+xml" to listOf("tmx"),
    "application/ead+xml" to listOf("ead"),
    "application/mei+xml" to listOf("mei"),
    // A simulation experiment names itself by its sedml
    // root, an evolutionary record by its nexml root, a
    // phylogeny by its phyloxml root, and a mathematical
    // document by its omdoc root.
    "application/sedml+xml" to listOf("sedml"),
    "application/nexml+xml" to listOf("nexml"),
    "application/phyloxml+xml" to listOf("phyloxml"),
    "application/omdoc+xml" to listOf("omdoc"),
    // A search response names itself by any of its three
    // operation roots, a capabilities document by its
    // xcap-caps root, a presence update by its pidf-diff
    // root (or, carrying the whole document instead of
    // the change, by the presence root above), and a
    // call script by its cpl root.
    "application/sru+xml" to listOf(
        "searchretrieveresponse", "explainresponse",
        "scanresponse",
    ),
    "application/xcap-caps+xml" to listOf("xcap-caps"),
    "application/pidf-diff+xml" to
        listOf("pidf-diff", "presence"),
    "application/cpl+xml" to listOf("cpl"),
    // A service message names itself by its Envelope
    // root, a discovery document by its rsd root, a
    // standards draft by its rfc root, and a registry
    // message by its epp root.
    "application/soap+xml" to listOf("envelope"),
    "application/rsd+xml" to listOf("rsd"),
    "application/rfc+xml" to listOf("rfc"),
    "application/epp+xml" to listOf("epp"),
    // An encrypted document names itself by its
    // EncryptedData root, a trust list by its
    // TrustServiceStatusList root, a map style by its
    // StyledLayerDescriptor root, and a sync document
    // by its SyncML root.
    "application/xenc+xml" to listOf("encrypteddata"),
    "application/vnd.etsi.tsl+xml" to
        listOf("trustservicestatuslist"),
    "application/vnd.ogc.sld+xml" to
        listOf("styledlayerdescriptor"),
    "application/vnd.syncml+xml" to listOf("syncml"),
    // A news item names itself by its newsItem root, a
    // concept item by its conceptItem root, a package
    // item by its packageItem root, and a planning item
    // by its planningItem root.
    "application/vnd.iptc.g2.newsitem+xml" to
        listOf("newsitem"),
    "application/vnd.iptc.g2.conceptitem+xml" to
        listOf("conceptitem"),
    "application/vnd.iptc.g2.packageitem+xml" to
        listOf("packageitem"),
    "application/vnd.iptc.g2.planningitem+xml" to
        listOf("planningitem"),
    // A category document names itself by its categories
    // root, a service document by its service root, a
    // knowledge item by its knowledgeItem root, and a
    // map-service capabilities document by either of its
    // two roots, the current spelling or the older one,
    // under the one kind.
    "application/atomcat+xml" to listOf("categories"),
    "application/atomsvc+xml" to listOf("service"),
    "application/vnd.iptc.g2.knowledgeitem+xml" to
        listOf("knowledgeitem"),
    "application/vnd.ogc.wms_xml" to
        listOf("wms_capabilities", "wmt_ms_capabilities"),
    // A wireless page names itself by its wml root, a
    // user-interface document by its window root, a
    // property list by its plist root, and a word-processor
    // document by its abiword root.
    "text/vnd.wap.wml" to listOf("wml"),
    "application/vnd.mozilla.xul+xml" to listOf("window"),
    "application/x-plist" to listOf("plist"),
    "application/x-abiword" to listOf("abiword"),
    // An interface definition names itself by its
    // interface root, a form definition by its ui root,
    // a mind map by its map root, and a diagram by its
    // diagram root.
    "application/x-glade" to listOf("interface"),
    "application/x-designer" to listOf("ui"),
    "application/x-freemind" to listOf("map"),
    "application/x-dia-diagram" to listOf("diagram"),
    // A geographic feature collection names itself by
    // its FeatureCollection root, a feature-service
    // document by its WFS_Capabilities root (its feature
    // answer carries that same collection root and is
    // named the collection it is), a coverage-service
    // document by its WCS_Capabilities root (or its
    // CoverageDescription answer), and a map-service
    // error by its ServiceExceptionReport root.
    "application/vnd.ogc.gml+xml" to
        listOf("featurecollection"),
    "application/vnd.ogc.wfs_xml" to
        listOf("wfs_capabilities"),
    "application/vnd.ogc.wcs_xml" to
        listOf("wcs_capabilities", "coveragedescription"),
    "application/vnd.ogc.se_xml" to
        listOf("serviceexceptionreport"),
    // A graph document names itself by its graphml root,
    // a chemistry document by its cml root, a DAISY book
    // by its dtbook root, and a form document by its
    // xdp root.
    "application/graphml+xml" to listOf("graphml"),
    "chemical/x-cml" to listOf("cml"),
    "application/x-dtbook+xml" to listOf("dtbook"),
    "application/vnd.adobe.xdp+xml" to listOf("xdp"),
    // A form-data document names itself by its xfdf root,
    // a statechart by its scxml root, a pipeline document
    // by its pipeline or declare-step root, and a
    // software-identification tag by its SoftwareIdentity
    // root.
    "application/vnd.adobe.xfdf" to listOf("xfdf"),
    "application/scxml+xml" to listOf("scxml"),
    "application/xproc+xml" to
        listOf("pipeline", "declare-step"),
    "application/swid+xml" to listOf("softwareidentity"),
    // A harvest response names itself by its OAI-PMH
    // root, a catalogue response by its
    // GetRecordsResponse or GetRecordByIdResponse root,
    // an access-policy document by its Policy or
    // PolicySet root, and a service error by its
    // ExceptionReport root.
    "application/oai-pmh+xml" to listOf("oai-pmh"),
    "application/vnd.ogc.csw_xml" to
        listOf("getrecordsresponse", "getrecordbyidresponse"),
    "application/xacml+xml" to
        listOf("policy", "policyset"),
    "application/vnd.ogc.ows_xml" to
        listOf("exceptionreport"),
    // A catalog item names itself by its catalogItem
    // root, a news document by its NewsML root, a
    // filter document by its Filter root, and a
    // location-service answer by any of its response
    // roots.
    "application/vnd.iptc.g2.catalogitem+xml" to
        listOf("catalogitem"),
    "application/newsml+xml" to listOf("newsml"),
    "application/vnd.ogc.filter+xml" to listOf("filter"),
    "application/lost+xml" to listOf(
        "findserviceresponse", "listservicesresponse",
        "getserviceboundaryresponse",
        "listservicesbylocationresponse",
    ),
    // A key container names itself by its KeyContainer
    // root, a problem document by its problem root, a
    // sign-in assertion by its Assertion root, and a
    // load-control document by its load-control root.
    "application/pskc+xml" to listOf("keycontainer"),
    "application/problem+xml" to listOf("problem"),
    "application/samlassertion+xml" to
        listOf("assertion"),
    "application/load-control+xml" to
        listOf("load-control"),
    // A sensor list names itself by its senml root, a
    // module document by its module root, a location
    // answer by its locationResponse root, and a
    // configuration error by its xcap-error root.
    "application/senml+xml" to listOf("senml"),
    "application/yin+xml" to listOf("module"),
    "application/held+xml" to listOf("locationresponse"),
    "application/xcap-error+xml" to listOf("xcap-error"),
    // A discovery document names itself by its XRDS
    // root, a signature document by its Signature root,
    // an interface description by its
    // uiSocketDescription root, and a target description
    // by its targetDescription root.
    "application/xrds+xml" to listOf("xrds"),
    "application/dsig+xml" to listOf("signature"),
    "application/urc-uisocketdesc+xml" to
        listOf("uisocketdescription"),
    "application/urc-targetdesc+xml" to
        listOf("targetdescription"),
    // A cell model names itself by its model root, a
    // catalogue record by its collection or record root,
    // a resource list by its list root, and an optimised
    // package part by its Include root.
    "application/cellml+xml" to listOf("model"),
    "application/marcxml+xml" to
        listOf("collection", "record"),
    "application/rlmi+xml" to listOf("list"),
    "application/xop+xml" to listOf("include"),
    // A patch error names itself by its
    // patch-ops-error root, a resource-list change by
    // its resource-lists-diff root, and a data patch
    // by its yang-patch root. (The older download
    // description shares the metalink root judged
    // above, so it needs no entry of its own here.)
    "application/patch-ops-error+xml" to
        listOf("patch-ops-error"),
    "application/resource-lists-diff+xml" to
        listOf("resource-lists-diff"),
    "application/yang-patch+xml" to listOf("yang-patch"),
    // An installer script names itself by its
    // installer-gui-script root (or the older
    // installer-script spelling), a streaming manifest
    // by its SmoothStreamingMedia root, and a mobile
    // download descriptor by its media root. (A
    // device-management document shares the SyncML
    // root judged above, so it needs no entry of its
    // own here.)
    "application/vnd.apple.installer+xml" to
        listOf("installer-gui-script", "installer-script"),
    "application/vnd.ms-sstr+xml" to
        listOf("smoothstreamingmedia"),
    "application/vnd.oma.dd+xml" to listOf("media"),
    // A launch descriptor names itself by its jnlp
    // root, a media metafile by its ASX root, a layout
    // document by its SCRIBUSUTF8NEW root (or either
    // older spelling), and a rights initiator by its
    // PlayReadyInitiator root.
    "application/x-java-jnlp-file" to listOf("jnlp"),
    "video/x-ms-asx" to listOf("asx"),
    "application/vnd.scribus" to listOf(
        "scribusutf8new", "scribusutf8", "scribus",
    ),
    "application/vnd.ms-playready.initiator+xml" to
        listOf("playreadyinitiator"),
    // A score document names itself by its museScore
    // root, a model-exchange document by its XMI root,
    // a video-editor project by its mlt root, and a
    // city model by its CityModel root.
    "application/x-musescore+xml" to listOf("musescore"),
    "application/vnd.xmi+xml" to listOf("xmi"),
    "application/x-kdenlive" to listOf("mlt"),
    "application/vnd.ogc.citygml+xml" to
        listOf("citymodel"),
    // A music project names itself by its lmms-project
    // root (or the older multimediaproject spelling), a
    // circuit design by its eagle root, an animation by
    // its canvas root, and a bank statement by its OFX
    // root.
    "application/x-lmms-project" to
        listOf("lmms-project", "multimediaproject"),
    "application/x-eagle" to listOf("eagle"),
    "application/x-synfig" to listOf("canvas"),
    "application/x-ofx" to listOf("ofx"),
    // A form names itself by its XFDL root, a news
    // message by its newsMessage root, a station
    // record by its FDSNStationXML root, and a survey
    // model by its LandXML root.
    "application/vnd.xfdl" to listOf("xfdl"),
    "application/vnd.iptc.g2.newsmessage+xml" to
        listOf("newsmessage"),
    "application/vnd.fdsn.stationxml+xml" to
        listOf("fdsnstationxml"),
    "application/x-landxml" to listOf("landxml"),
    // A citation style names itself by its style root, a
    // diagram by its mxfile root (or the bare
    // mxGraphModel spelling), a manifest patch by its
    // Patch root, and a rights object by its rights root.
    "application/vnd.citationstyles.style+xml" to
        listOf("style"),
    "application/vnd.jgraph.mxfile" to
        listOf("mxfile", "mxgraphmodel"),
    "application/dash-patch+xml" to listOf("patch"),
    "application/vnd.oma.drm.rights+xml" to
        listOf("rights"),
    // A chemistry drawing names itself by its CDXML root.
    // (A trusted list was already judged by its
    // TrustServiceStatusList root above, a media playlist
    // shares the smil root judged above, and a Quicken or
    // QuickBooks statement shares the OFX root and header
    // lines judged above, so none of those needs an entry
    // of its own here.)
    "application/vnd.chemdraw+xml" to listOf("cdxml"),
    // A bill of materials names itself by its bom root, a
    // wireframe by its mockup root, an accounts book by
    // its gnc-v2 root, and a print ticket by its
    // PrintTicket root.
    "application/vnd.cyclonedx+xml" to listOf("bom"),
    "application/vnd.balsamiq.bmml+xml" to
        listOf("mockup"),
    "application/x-gnucash" to listOf("gnc-v2"),
    "application/vnd.ms-printing.printticket+xml" to
        listOf("printticket"),
    // A landmark collection names itself by its
    // landmarkCollection root, a device description by
    // its MgmtTree root, a client message by its
    // WV-CSP-Message root, and a server message by its
    // WV-SSP-Message root.
    "application/vnd.nokia.landmarkcollection+xml" to
        listOf("landmarkcollection"),
    "application/vnd.syncml.dmddf+xml" to
        listOf("mgmttree"),
    "application/vnd.wv.csp+xml" to
        listOf("wv-csp-message"),
    "application/vnd.wv.ssp+xml" to
        listOf("wv-ssp-message"),
    // A typing notice names itself by its isComposing
    // root, a key-press request by its kpml-request
    // root, a key-press answer by its kpml-response
    // root, and push-to-talk settings by their
    // poc-settings root.
    "application/im-iscomposing+xml" to
        listOf("iscomposing"),
    "application/kpml-request+xml" to
        listOf("kpml-request"),
    "application/kpml-response+xml" to
        listOf("kpml-response"),
    "application/poc-settings+xml" to
        listOf("poc-settings"),
    // An IMS service note names itself by its ims-3gpp
    // root, a supplementary-services document by its
    // simservs root, a USSD message by its ussd-data
    // root, and a mid-call note by its mid-call root.
    "application/3gpp-ims+xml" to listOf("ims-3gpp"),
    "application/vnd.etsi.simservs+xml" to
        listOf("simservs"),
    "application/vnd.3gpp.ussd+xml" to
        listOf("ussd-data"),
    "application/vnd.3gpp.mid-call+xml" to
        listOf("mid-call"),
    // A mission-critical talk note names itself by its
    // mcpttinfo root, a data note by its mcdatainfo
    // root, a video note by its mcvideoinfo root, and
    // a location note by its location-info root. (The
    // data and video location notes share that root,
    // so they join its family below.)
    "application/vnd.3gpp.mcptt-info+xml" to
        listOf("mcpttinfo"),
    "application/vnd.3gpp.mcdata-info+xml" to
        listOf("mcdatainfo"),
    "application/vnd.3gpp.mcvideo-info+xml" to
        listOf("mcvideoinfo"),
    "application/vnd.3gpp.mcptt-location-info+xml" to
        listOf("location-info"),
    // A mission-critical talk broadcast-usage note names
    // itself by its mcptt-mbms-usage-info root, a data
    // one by its mcdata-mbms-usage-info root, a video one
    // by its mcvideo-mbms-usage-info root, and the newer
    // talk broadcast-usage note by its
    // mcptt-mbs-usage-info root.
    "application/vnd.3gpp.mcptt-mbms-usage-info+xml" to
        listOf("mcptt-mbms-usage-info"),
    "application/vnd.3gpp.mcdata-mbms-usage-info+xml" to
        listOf("mcdata-mbms-usage-info"),
    "application/vnd.3gpp.mcvideo-mbms-usage-info+xml" to
        listOf("mcvideo-mbms-usage-info"),
    "application/vnd.3gpp.mcptt-mbs-usage-info+xml" to
        listOf("mcptt-mbs-usage-info"),
    // The newer video broadcast-usage note names itself
    // by its mcvideo-mbs-usage-info root. A SEAL note
    // names itself by its seal-request-uri root, a SEAL
    // unicast note by its unicast-info or
    // seal-unicast-info root, a SEAL broadcast-usage
    // note by its mbms-info or seal-mbms-usage-info
    // root, and the newer SEAL broadcast-usage note by
    // its seal-mbs-usage-info or mbs-info root.
    "application/vnd.3gpp.mcvideo-mbs-usage-info+xml" to
        listOf("mcvideo-mbs-usage-info"),
    "application/vnd.3gpp.seal-info+xml" to
        listOf("seal-request-uri"),
    "application/vnd.3gpp.seal-unicast-info+xml" to
        listOf("unicast-info", "seal-unicast-info"),
    "application/vnd.3gpp.seal-mbms-usage-info+xml" to
        listOf("mbms-info", "seal-mbms-usage-info"),
    "application/vnd.3gpp.seal-mbs-usage-info+xml" to
        listOf("seal-mbs-usage-info", "mbs-info"),
    // A SEAL network quality note names itself by its
    // network-qos-management-info or
    // seal-network-qos-management-info root, and a SEAL
    // application-requirements note by its
    // seal-app-comm-info root. (The SEAL location note
    // shares the location-info root above, so it joins
    // that family below.)
    "application/vnd.3gpp.seal-network-qos-management-info+xml" to
        listOf(
            "network-qos-management-info",
            "seal-network-qos-management-info",
        ),
    "application/vnd.3gpp.seal-app-comm-requirements-info+xml" to
        listOf("seal-app-comm-info", "seal-appcomm-info"),
    // A WAP service indication names itself by its si
    // root, a service load by its sl root, a cache
    // operation by its co root, and a provisioning
    // document by its wap-provisioningdoc root.
    "text/vnd.wap.si" to listOf("si"),
    "text/vnd.wap.sl" to listOf("sl"),
    "text/vnd.wap.co" to listOf("co"),
    "text/vnd.wap.connectivity-xml" to
        listOf("wap-provisioningdoc"),
    // An email notification names itself by its emn
    // root, and a synced email object by its
    // OMA-MEM-DS-EmailObject root.
    "text/vnd.wap.emn+xml" to listOf("emn"),
    "application/vnd.omads-email+xml" to
        listOf("oma-mem-ds-emailobject"),
    // An imaging document names itself by its
    // NativeDicomModel root, and a clinical document by
    // its ClinicalDocument root.
    "application/dicom+xml" to listOf("nativedicommodel"),
    "application/cda+xml" to listOf("clinicaldocument"),
    // A privacy-policy document names itself by its
    // ruleset root, a search description by its
    // OpenSearchDescription root (or the older
    // SearchPlugin spelling), and a document directory
    // by its xcap-directory root.
    "application/auth-policy+xml" to listOf("ruleset"),
    "application/opensearchdescription+xml" to
        listOf("opensearchdescription", "searchplugin"),
    "application/vnd.oma.xcap-directory+xml" to
        listOf("xcap-directory"),
)

/** The map, route, feed, scene, streaming, score or document kind named, or null. */
private fun sniffXmlKindMime(prefix: ByteArray, length: Int): String? {
    // A statement in the older spelling opens with its
    // header lines, not markup; the root follows them.
    if (matchesAscii(prefix, textKindStart(prefix, length), length, "ofxheader:")) {
        return "application/x-ofx"
    }
    // A packed form opens with its own kind and encoding
    // named on the first line, not markup; the root
    // follows inside the packed body.
    if (matchesAscii(
            prefix, textKindStart(prefix, length), length,
            "application/vnd.xfdl;",
        )
    ) {
        return "application/vnd.xfdl"
    }
    val root = xmlRootName(prefix, length)
    if (root != null) {
        for ((mime, names) in XML_KIND_ROOTS) {
            if (root in names) return mime
        }
        return null
    }
    return if (geoJsonVerdict(prefix, length) == GEOJSON_YES) {
        "application/geo+json"
    } else {
        null
    }
}

/** Whether a short body could still be [kind]'s start. */
private fun couldBeXmlKindStart(
    kind: String,
    prefix: ByteArray,
    length: Int,
): Boolean {
    if (kind == "application/geo+json") {
        return geoJsonVerdict(prefix, length) == GEOJSON_COULD_BE
    }
    val roots = XML_KIND_ROOTS[kind] ?: return false
    // A statement cut off inside its header lines could
    // still be one; the whole header is sniffed above.
    if (kind == "application/x-ofx" &&
        couldBeTextKindStart(prefix, length, "ofxheader:")
    ) {
        return true
    }
    // A packed form cut off inside its first line could
    // still be one; the whole line is sniffed above.
    if (kind == "application/vnd.xfdl" &&
        couldBeTextKindStart(
            prefix, length, "application/vnd.xfdl;",
        )
    ) {
        return true
    }
    val partial = xmlPartialRootName(prefix, length) ?: return false
    // No root name held yet (the body ends inside its
    // declaration or a comment before it) could still be
    // any of these; a held fragment must be one of this
    // kind's roots, either spelling of a score included.
    return partial.isEmpty() || roots.any { it.startsWith(partial) }
}

/**
 * The root element's name, lowercased and without any
 * namespace prefix, or null when the opening holds no
 * complete root tag: not markup, or cut off before the
 * name is ended by blank space, a slash or the bracket.
 * An XML declaration, processing instructions, comments
 * and a doctype before the root are stepped over.
 */
private fun xmlRootName(prefix: ByteArray, length: Int): String? {
    val at = xmlRootTagStart(prefix, length) ?: return null
    var end = at
    while (end < length && isXmlNameByte(prefix[end])) end++
    if (end == at || end >= length) return null
    val after = prefix[end]
    if (!after.isPageBlank() && after != '>'.code.toByte() &&
        after != '/'.code.toByte()
    ) {
        return null
    }
    return xmlNameText(prefix, at, end)
}

/**
 * The root name fragment a cut-off body holds, empty when
 * it ends before the name begins, or null when the
 * opening already rules a root element out: not markup,
 * a complete root of some other name, or a name ended by
 * a character no tag name ends with.
 */
private fun xmlPartialRootName(prefix: ByteArray, length: Int): String? {
    val at = xmlRootTagStart(prefix, length)
    if (at == null) {
        return if (xmlOpeningCouldContinue(prefix, length)) "" else null
    }
    var end = at
    while (end < length && isXmlNameByte(prefix[end])) end++
    if (end < length) return null
    if (end == at) return ""
    return xmlNameText(prefix, at, end)
}

private fun xmlNameText(prefix: ByteArray, at: Int, end: Int): String {
    val text = String(prefix, at, end - at, Charsets.US_ASCII).lowercase()
    return text.substringAfterLast(':')
}

private fun isXmlNameByte(byte: Byte): Boolean {
    val value = byte.toInt() and 0xFF
    return value in 'a'.code..'z'.code || value in 'A'.code..'Z'.code ||
        value in '0'.code..'9'.code || value == '_'.code ||
        value == '-'.code || value == '.'.code || value == ':'.code
}

/**
 * Where the root tag's name begins, past a byte-order
 * mark, blank space, declarations, processing
 * instructions, comments and a doctype, or null when no
 * complete root tag opening is held.
 */
private fun xmlRootTagStart(prefix: ByteArray, length: Int): Int? {
    var at = textKindStart(prefix, length)
    while (true) {
        while (at < length && prefix[at].isPageBlank()) at++
        if (at + 1 >= length || prefix[at] != '<'.code.toByte()) return null
        val next = prefix[at + 1]
        when {
            next == '?'.code.toByte() -> {
                val close = indexOfAscii(prefix, at + 2, length, "?>")
                if (close < 0) return null
                at = close + 2
            }
            next == '!'.code.toByte() -> {
                if (matchesAscii(prefix, at, length, "<!--")) {
                    val close = indexOfAscii(prefix, at + 4, length, "-->")
                    if (close < 0) return null
                    at = close + 3
                } else {
                    // A doctype ends at its bracket; an internal
                    // subset in square brackets can hold one of
                    // its own, so only a bracket past the subset
                    // closes it.
                    var scan = at + 2
                    var subset = false
                    var closed = false
                    while (scan < length) {
                        val byte = prefix[scan]
                        if (byte == '['.code.toByte()) subset = true
                        if (byte == ']'.code.toByte()) subset = false
                        if (byte == '>'.code.toByte() && !subset) {
                            closed = true
                            break
                        }
                        scan++
                    }
                    if (!closed) return null
                    at = scan + 1
                }
            }
            else -> return at + 1
        }
    }
}

/**
 * Whether a body with no root tag held yet could still
 * grow one: it ends inside blank space, a declaration, a
 * comment, a doctype, or the lone bracket that opens a
 * tag. Anything else at the start is not markup.
 */
private fun xmlOpeningCouldContinue(prefix: ByteArray, length: Int): Boolean {
    var at = textKindStart(prefix, length)
    var seenMarkup = false
    while (true) {
        while (at < length && prefix[at].isPageBlank()) at++
        // A byte-order mark or blank space alone names
        // nothing yet; past a whole declaration, the root
        // could still be on its way.
        if (at >= length) return seenMarkup
        if (prefix[at] != '<'.code.toByte()) return false
        seenMarkup = true
        if (at + 1 >= length) return true
        val next = prefix[at + 1]
        when {
            next == '?'.code.toByte() -> {
                val close = indexOfAscii(prefix, at + 2, length, "?>")
                if (close < 0) return true
                at = close + 2
            }
            next == '!'.code.toByte() -> {
                if (matchesAscii(prefix, at, length, "<!--")) {
                    val close = indexOfAscii(prefix, at + 4, length, "-->")
                    if (close < 0) return true
                    at = close + 3
                } else if (at + 3 >= length &&
                    "<!--".startsWith(
                        String(prefix, at, length - at, Charsets.US_ASCII),
                    )
                ) {
                    return true
                } else {
                    var scan = at + 2
                    var subset = false
                    var closed = false
                    while (scan < length) {
                        val byte = prefix[scan]
                        if (byte == '['.code.toByte()) subset = true
                        if (byte == ']'.code.toByte()) subset = false
                        if (byte == '>'.code.toByte() && !subset) {
                            closed = true
                            break
                        }
                        scan++
                    }
                    if (!closed) return true
                    at = scan + 1
                }
            }
            // A root tag opening is held, so this is not the
            // no-root case at all.
            else -> return false
        }
    }
}

private fun indexOfAscii(
    prefix: ByteArray,
    from: Int,
    length: Int,
    word: String,
): Int {
    for (at in from..length - word.length) {
        if (matchesAscii(prefix, at, length, word)) return at
    }
    return -1
}

private const val GEOJSON_NO = 0
private const val GEOJSON_YES = 1
private const val GEOJSON_COULD_BE = 2

private val GEOJSON_TYPES = setOf(
    "Feature", "FeatureCollection", "Point", "MultiPoint",
    "LineString", "MultiLineString", "Polygon", "MultiPolygon",
    "GeometryCollection",
)

/**
 * Judges a JSON opening as the map kind: yes when its
 * top-level type names a map object, could-be when the
 * body ends before that type has arrived (other keys can
 * come first, and a long one can push the type past what
 * was read), and no when the top level is complete with
 * another type or none, or the opening is not an object.
 * A type nested inside another value does not count: a
 * plain answer that merely carries a map inside it is
 * not itself the map file.
 */
private fun geoJsonVerdict(prefix: ByteArray, length: Int): Int {
    var at = textKindStart(prefix, length)
    while (at < length && prefix[at].isPageBlank()) at++
    // A byte-order mark or blank space alone names nothing.
    if (at >= length) return GEOJSON_NO
    if (prefix[at] != '{'.code.toByte()) return GEOJSON_NO
    at++
    var depth = 1
    while (at < length) {
        val byte = prefix[at]
        when {
            byte == '"'.code.toByte() -> {
                val string = jsonStringAt(prefix, at, length)
                    ?: return GEOJSON_COULD_BE
                val (text, after) = string
                if (depth == 1) {
                    var scan = after
                    while (scan < length && prefix[scan].isPageBlank()) scan++
                    if (scan < length && prefix[scan] == ':'.code.toByte()) {
                        if (text == "type") {
                            scan++
                            while (scan < length &&
                                prefix[scan].isPageBlank()
                            ) {
                                scan++
                            }
                            if (scan >= length) return GEOJSON_COULD_BE
                            if (prefix[scan] != '"'.code.toByte()) {
                                return GEOJSON_NO
                            }
                            val value = jsonStringAt(prefix, scan, length)
                                ?: return GEOJSON_COULD_BE
                            return if (value.first in GEOJSON_TYPES) {
                                GEOJSON_YES
                            } else {
                                GEOJSON_NO
                            }
                        }
                        at = scan + 1
                        continue
                    }
                }
                at = after
            }
            byte == '{'.code.toByte() || byte == '['.code.toByte() -> {
                depth++
                at++
            }
            byte == '}'.code.toByte() || byte == ']'.code.toByte() -> {
                depth--
                if (depth == 0) return GEOJSON_NO
                at++
            }
            else -> at++
        }
    }
    return GEOJSON_COULD_BE
}

/**
 * The string opening at [at] and where it ends, or null
 * when the body ends inside it. Escapes are stepped over
 * without decoding: the keys and values judged here are
 * plain words, and an escaped spelling of one is not
 * claimed.
 */
private fun jsonStringAt(
    prefix: ByteArray,
    at: Int,
    length: Int,
): Pair<String, Int>? {
    var scan = at + 1
    while (scan < length) {
        val byte = prefix[scan]
        if (byte == '\\'.code.toByte()) {
            scan += 2
            continue
        }
        if (byte == '"'.code.toByte()) {
            return String(
                prefix, at + 1, scan - at - 1, Charsets.UTF_8,
            ) to scan + 1
        }
        scan++
    }
    return null
}

private const val GLTF_NO = 0
private const val GLTF_YES = 1
private const val GLTF_COULD_BE = 2

/**
 * Judges a JSON opening as the glTF scene kind: yes when
 * its top-level asset entry is an object holding a
 * version naming a glTF release, could-be when the body
 * ends before that entry or its version has arrived
 * (other keys can come first, and a long one can push it
 * past what was read), and no when the top level or the
 * asset entry closes without one, the asset is no
 * object, its version names no release, or the opening
 * is not an object. An asset nested inside another value
 * does not count: a plain answer that merely carries a
 * scene inside it is not itself the scene file. The
 * binary spelling names itself by its own signature
 * above and is judged there.
 */
private fun gltfVerdict(prefix: ByteArray, length: Int): Int {
    var at = textKindStart(prefix, length)
    while (at < length && prefix[at].isPageBlank()) at++
    // A byte-order mark or blank space alone names nothing.
    if (at >= length) return GLTF_NO
    if (prefix[at] != '{'.code.toByte()) return GLTF_NO
    at++
    var depth = 1
    var inAsset = false
    while (at < length) {
        val byte = prefix[at]
        when {
            byte == '"'.code.toByte() -> {
                val string = jsonStringAt(prefix, at, length)
                    ?: return GLTF_COULD_BE
                val (text, after) = string
                val wanted = if (inAsset && depth == 2) {
                    "version"
                } else if (!inAsset && depth == 1) {
                    "asset"
                } else {
                    null
                }
                if (wanted != null && text == wanted) {
                    var scan = after
                    while (scan < length &&
                        prefix[scan].isPageBlank()
                    ) {
                        scan++
                    }
                    if (scan < length &&
                        prefix[scan] == ':'.code.toByte()
                    ) {
                        scan++
                        while (scan < length &&
                            prefix[scan].isPageBlank()
                        ) {
                            scan++
                        }
                        if (scan >= length) return GLTF_COULD_BE
                        if (!inAsset) {
                            if (prefix[scan] != '{'.code.toByte()) {
                                return GLTF_NO
                            }
                            inAsset = true
                            depth = 2
                            at = scan + 1
                            continue
                        }
                        if (prefix[scan] != '"'.code.toByte()) {
                            return GLTF_NO
                        }
                        val value = jsonStringAt(prefix, scan, length)
                            ?: return GLTF_COULD_BE
                        return if (isGltfVersion(value.first)) {
                            GLTF_YES
                        } else {
                            GLTF_NO
                        }
                    }
                }
                at = after
            }
            byte == '{'.code.toByte() || byte == '['.code.toByte() -> {
                depth++
                at++
            }
            byte == '}'.code.toByte() || byte == ']'.code.toByte() -> {
                depth--
                // The asset entry closing without a version,
                // or the top level closing without an asset,
                // is a plain answer, not a scene.
                if (depth == 0 || (inAsset && depth < 2)) {
                    return GLTF_NO
                }
                at++
            }
            else -> at++
        }
    }
    return GLTF_COULD_BE
}

/** A glTF release name: a major and minor number, dotted. */
private fun isGltfVersion(text: String): Boolean {
    val dot = text.indexOf('.')
    if (dot <= 0 || dot >= text.length - 1) return false
    return text.all { it in '0'..'9' || it == '.' } &&
        text.count { it == '.' } == 1
}

private const val TORRENT_NO = 0
private const val TORRENT_YES = 1
private const val TORRENT_COULD_BE = 2

/**
 * Judges a bencoded opening as the torrent kind: yes when
 * its top-level dictionary holds an info dictionary, the
 * one entry every torrent carries, could-be when the body
 * ends before that entry has arrived (a long announce
 * list or comment can push it past what was read), and no
 * when the dictionary closes without one, the info is no
 * dictionary, or the opening is not a dictionary at all.
 * An info nested inside another value, or named inside a
 * string, does not count: a plain answer that merely
 * carries the word is not itself the torrent file.
 */
private fun torrentVerdict(prefix: ByteArray, length: Int): Int {
    if (length == 0 || prefix[0] != 'd'.code.toByte()) {
        return TORRENT_NO
    }
    val scan = BencodeScan(prefix, length, 1)
    while (true) {
        if (scan.at >= length) return TORRENT_COULD_BE
        if (prefix[scan.at] == 'e'.code.toByte()) return TORRENT_NO
        val key = scan.string() ?: return scan.verdict
        if (key == "info") {
            if (scan.at >= length) return TORRENT_COULD_BE
            return if (prefix[scan.at] == 'd'.code.toByte()) {
                TORRENT_YES
            } else {
                TORRENT_NO
            }
        }
        if (!scan.skipValue()) return scan.verdict
    }
}

/**
 * A walk over bencoded bytes that only steps over values,
 * telling a body cut off inside one (could-be) from bytes
 * no writer of the format produces (no).
 */
private class BencodeScan(
    private val prefix: ByteArray,
    private val length: Int,
    var at: Int,
) {
    var verdict: Int = TORRENT_NO
        private set

    /**
     * The string at the walk, or null with [verdict] set:
     * cut off inside its length or its bytes, or not a
     * string opening at all.
     */
    fun string(): String? {
        val start = stringStart() ?: return null
        val text = String(
            prefix, start, at - start, Charsets.US_ASCII,
        )
        return text
    }

    /** Steps over one whole value; false with [verdict] set. */
    fun skipValue(): Boolean {
        if (at >= length) {
            verdict = TORRENT_COULD_BE
            return false
        }
        return when (prefix[at]) {
            'i'.code.toByte() -> skipInteger()
            'l'.code.toByte(), 'd'.code.toByte() -> skipContainer()
            in '0'.code.toByte()..'9'.code.toByte() ->
                stringStart() != null
            else -> {
                verdict = TORRENT_NO
                false
            }
        }
    }

    /**
     * Where the string at the walk begins, with the walk
     * moved past its bytes, or null with [verdict] set.
     * A length naming more bytes than were read is a body
     * cut off inside the string, however long it claims.
     */
    private fun stringStart(): Int? {
        var size = 0L
        var digits = 0
        while (at < length &&
            prefix[at] in '0'.code.toByte()..'9'.code.toByte()
        ) {
            size = size * 10 + (prefix[at] - '0'.code.toByte())
            if (size > length) {
                // Past every byte read, the exact length no
                // longer matters; cap it so a long digit run
                // cannot overflow.
                size = length + 1L
            }
            digits++
            at++
        }
        if (at >= length) {
            verdict = if (digits > 0) TORRENT_COULD_BE else TORRENT_NO
            return null
        }
        if (digits == 0 || prefix[at] != ':'.code.toByte()) {
            verdict = TORRENT_NO
            return null
        }
        at++
        if (size > length - at) {
            verdict = TORRENT_COULD_BE
            return null
        }
        val start = at
        at += size.toInt()
        return start
    }

    private fun skipInteger(): Boolean {
        at++
        if (at < length && prefix[at] == '-'.code.toByte()) at++
        var digits = 0
        while (at < length &&
            prefix[at] in '0'.code.toByte()..'9'.code.toByte()
        ) {
            digits++
            at++
        }
        if (at >= length) {
            verdict = TORRENT_COULD_BE
            return false
        }
        if (digits == 0 || prefix[at] != 'e'.code.toByte()) {
            verdict = TORRENT_NO
            return false
        }
        at++
        return true
    }

    private fun skipContainer(): Boolean {
        var depth = 0
        while (true) {
            if (at >= length) {
                verdict = TORRENT_COULD_BE
                return false
            }
            when (prefix[at]) {
                'l'.code.toByte(), 'd'.code.toByte() -> {
                    depth++
                    at++
                }
                'e'.code.toByte() -> {
                    depth--
                    at++
                    if (depth == 0) return true
                }
                'i'.code.toByte() -> if (!skipInteger()) return false
                in '0'.code.toByte()..'9'.code.toByte() ->
                    if (stringStart() == null) return false
                else -> {
                    verdict = TORRENT_NO
                    return false
                }
            }
        }
    }
}

private const val PDF_HEADER = "%pdf-"

/**
 * Signatures by the kind they name, keyed by that kind's
 * canonical type. The zip entry covers the whole zip family
 * (Office documents, EPUB, APK and kin, told apart by the
 * declared type, not the opening bytes); the ftyp entries
 * name the MP4 family by brand, audio brands apart.
 */
private val FILE_SIGNATURES: Map<String, List<List<Int>>> = mapOf(
    "application/zip" to listOf(
        listOf(0x50, 0x4B, 0x03, 0x04),
        listOf(0x50, 0x4B, 0x05, 0x06),
        listOf(0x50, 0x4B, 0x07, 0x08),
    ),
    "application/gzip" to listOf(listOf(0x1F, 0x8B)),
    "application/x-7z-compressed" to listOf(
        listOf(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C),
    ),
    "application/vnd.rar" to listOf(
        listOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00),
        listOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00),
    ),
    // The block-size digit is part of a bzip2 opening: a
    // body that merely starts with the letters is not one.
    "application/x-bzip2" to (1..9).map { asciiSignature("BZh$it") },
    "application/x-xz" to listOf(
        listOf(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00),
    ),
    // A zstd frame, or one of its skippable frames, whose
    // first byte runs 0x50 to 0x5F over a fixed tail.
    "application/zstd" to listOf(listOf(0x28, 0xB5, 0x2F, 0xFD)) +
        (0x50..0x5F).map { listOf(it, 0x2A, 0x4D, 0x18) },
    // The current frame opening and the legacy one an older
    // writer still produces; both are the one claimed kind.
    "application/x-lz4" to listOf(
        listOf(0x04, 0x22, 0x4D, 0x18),
        listOf(0x02, 0x21, 0x4C, 0x18),
    ),
    // The archive and compression kinds the entries above
    // do not cover name themselves too, and a claimed one
    // whose bytes name none of these is an error answer,
    // not an archive to hand a reader that would fail on it
    // far from the download. The kinds with no opening of
    // their own stay unjudged under their own types rather
    // than guessed at: a brotli stream, an LZMA-alone file
    // and a raw snappy block open with their own data, so
    // only the framed snappy kind, which names itself
    // whole, is judged. An ACE or LHA archive names itself
    // past its header fields and is judged above instead.
    "application/x-lzip" to listOf(asciiSignature("LZIP")),
    "application/x-lzop" to listOf(
        listOf(0x89) + asciiSignature("LZO") +
            listOf(0x00, 0x0D, 0x0A, 0x1A, 0x0A),
    ),
    "application/x-bzip3" to listOf(asciiSignature("BZ3v1")),
    "application/x-snappy-framed" to listOf(
        listOf(0xFF, 0x06, 0x00, 0x00) + asciiSignature("sNaPpY"),
    ),
    "application/x-arj" to listOf(listOf(0x60, 0xEA)),
    "application/x-compress" to listOf(listOf(0x1F, 0x9D)),
    // A cpio archive in its text spellings names the kind
    // and its checksum habit in the first word; the older
    // binary kind carries its magic either way round.
    "application/x-cpio" to listOf(
        asciiSignature("070701"),
        asciiSignature("070702"),
        asciiSignature("070707"),
        listOf(0xC7, 0x71),
        listOf(0x71, 0xC7),
    ),
    // Legacy Office documents (doc, xls, ppt) share one
    // compound-file opening; the declared type tells them apart.
    "application/msword" to listOf(
        listOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1),
    ),
    "audio/wav" to listOf(
        asciiSignature("RIFF") + listOf(-1, -1, -1, -1) +
            asciiSignature("WAVE"),
        asciiSignature("RIFX") + listOf(-1, -1, -1, -1) +
            asciiSignature("WAVE"),
        // The large-file spellings of the same kind, naming
        // themselves where the plain one does.
        asciiSignature("RF64") + listOf(-1, -1, -1, -1) +
            asciiSignature("WAVE"),
        asciiSignature("BW64") + listOf(-1, -1, -1, -1) +
            asciiSignature("WAVE"),
    ),
    "audio/ogg" to listOf(asciiSignature("OggS")),
    "audio/flac" to listOf(asciiSignature("fLaC")),
    "audio/mp4" to listOf(
        ftypSignature("M4A "), ftypSignature("M4B "), ftypSignature("M4P "),
        ftypSignature("F4A "), ftypSignature("F4B "),
    ),
    // The brands a video of this family arrives under,
    // the newer picture codecs and the Flash spelling
    // included: a claimed one whose brand is missing here
    // would be refused under its own honest name.
    "video/mp4" to listOf(
        ftypSignature("isom"), ftypSignature("iso2"), ftypSignature("iso3"),
        ftypSignature("iso4"), ftypSignature("iso5"), ftypSignature("iso6"),
        ftypSignature("iso7"), ftypSignature("iso8"), ftypSignature("iso9"),
        ftypSignature("mp41"), ftypSignature("mp42"), ftypSignature("mp4v"),
        ftypSignature("mp4s"), ftypSignature("avc1"), ftypSignature("avc2"),
        ftypSignature("avc3"), ftypSignature("hev1"), ftypSignature("hvc1"),
        ftypSignature("vp09"), ftypSignature("av01"), ftypSignature("M4V "),
        ftypSignature("F4V "), ftypSignature("F4P "), ftypSignature("MSNV"),
        ftypSignature("dash"), ftypSignature("cmfc"), ftypSignature("cmfs"),
    ),
    "video/quicktime" to listOf(ftypSignature("qt  ")),
    "video/webm" to listOf(listOf(0x1A, 0x45, 0xDF, 0xA3)),
    "audio/midi" to listOf(asciiSignature("MThd")),
    "video/x-msvideo" to listOf(
        asciiSignature("RIFF") + listOf(-1, -1, -1, -1) +
            asciiSignature("AVI "),
    ),
    // The ASF header GUID, shared by WMV and WMA alike; the
    // declared type tells those apart, as with legacy Office.
    "video/x-ms-asf" to listOf(
        listOf(
            0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11,
            0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C,
        ),
    ),
    "video/x-flv" to listOf(asciiSignature("FLV") + listOf(0x01)),
    "video/3gpp" to listOf(
        ftypSignature("3gp4"), ftypSignature("3gp5"),
        ftypSignature("3gp6"), ftypSignature("3gp7"),
        ftypSignature("3gp8"), ftypSignature("3gp9"),
        ftypSignature("3ge6"), ftypSignature("3ge7"),
        ftypSignature("3gg6"),
    ),
    "video/3gpp2" to listOf(
        ftypSignature("3g2a"), ftypSignature("3g2b"),
        ftypSignature("3g2c"),
    ),
    "font/woff" to listOf(asciiSignature("wOFF")),
    "font/woff2" to listOf(asciiSignature("wOF2")),
    // A TrueType font, an Apple-flavoured one, or a
    // collection of them under the one family name.
    "font/ttf" to listOf(
        listOf(0x00, 0x01, 0x00, 0x00),
        asciiSignature("true"),
        asciiSignature("ttcf"),
    ),
    "font/otf" to listOf(asciiSignature("OTTO")),
    // The generic font kind is either of the two above
    // under one name, so it carries both openings; the
    // specific kinds come first in this table, so a
    // generic body still takes its specific name.
    "font/sfnt" to listOf(
        listOf(0x00, 0x01, 0x00, 0x00),
        asciiSignature("true"),
        asciiSignature("ttcf"),
        asciiSignature("OTTO"),
    ),
    // The older font kinds name themselves too: a compiled
    // bitmap font by its magic, a bitmap font in words by
    // its first line, a Type 1 font by its PostScript font
    // header (or the binary segment wrapper around that
    // header, whose length word says nothing on its own),
    // and a console font by either of its two magics. The
    // Type 1 opening sits before the plain PostScript one
    // below, so a font is not renamed a document. An
    // embedded web font names itself only by two letters
    // past its size words, too weak to judge, so that
    // declared type stays unjudged.
    "application/x-font-pcf" to listOf(
        listOf(0x01) + asciiSignature("fcp"),
    ),
    "application/x-font-bdf" to listOf(
        asciiSignature("STARTFONT "),
    ),
    "application/x-font-type1" to listOf(
        asciiSignature("%!PS-AdobeFont"),
        asciiSignature("%!FontType1"),
        listOf(0x80, 0x01, -1, -1, -1, -1) +
            asciiSignature("%!PS-AdobeFont"),
        listOf(0x80, 0x01, -1, -1, -1, -1) +
            asciiSignature("%!FontType1"),
    ),
    "application/x-font-linux-psf" to listOf(
        listOf(0x36, 0x04),
        listOf(0x72, 0xB5, 0x4A, 0x86),
    ),
    // A rich-text document and a PostScript one: words, but
    // words with an opening no error answer wears by chance.
    "application/rtf" to listOf(asciiSignature("{\\rtf")),
    "application/postscript" to listOf(asciiSignature("%!PS")),
    // A SQLite database names itself whole, NUL and all.
    "application/vnd.sqlite3" to listOf(
        asciiSignature("SQLite format 3") + listOf(0),
    ),
    "application/wasm" to listOf(listOf(0x00, 0x61, 0x73, 0x6D)),
    // Installable packages and the archive a Debian package
    // is: a claimed package whose bytes name none of these
    // is an error answer, not something to hand an installer.
    "application/vnd.ms-cab-compressed" to
        listOf(asciiSignature("MSCF")),
    "application/x-rpm" to listOf(listOf(0xED, 0xAB, 0xEE, 0xDB)),
    "application/x-archive" to listOf(asciiSignature("!<arch>\n")),
    // The remaining installable packages name themselves
    // too, and a claimed one whose bytes name none of
    // these is an error answer, not something to hand an
    // installer. A Mac installer archive opens with its
    // own letters and bang; a browser extension package
    // with its magic and a version word, 2 or 3,
    // little-endian, so a text file starting with those
    // letters is not one. A portable Linux app is a
    // program file whose header padding carries its own
    // mark and type, 1 or 2, eight bytes in; that
    // signature sits before the plain program opening
    // below, so the bytes take the app's name, not the
    // program kind's. The packages that are a known
    // archive inside share that opening in the groups
    // below and keep their declared name. The kinds whose
    // name sits elsewhere stay unjudged rather than
    // guessed at: a Mac disk image and a legacy virtual
    // disk carry theirs in a trailer at the end, an ISO
    // image names itself tens of kilobytes in, past what
    // is read here, and a Flatpak bundle opens with its
    // own data.
    "application/x-xar" to listOf(asciiSignature("xar!")),
    "application/x-chrome-extension" to listOf(
        asciiSignature("Cr24") + listOf(0x02, 0x00, 0x00, 0x00),
        asciiSignature("Cr24") + listOf(0x03, 0x00, 0x00, 0x00),
    ),
    "application/vnd.appimage" to listOf(
        listOf(0x7F) + asciiSignature("ELF") +
            listOf(-1, -1, -1, -1) + asciiSignature("AI") +
            listOf(0x01),
        listOf(0x7F) + asciiSignature("ELF") +
            listOf(-1, -1, -1, -1) + asciiSignature("AI") +
            listOf(0x02),
    ),
    "audio/x-aiff" to listOf(
        asciiSignature("FORM") + listOf(-1, -1, -1, -1) +
            asciiSignature("AIFF"),
        asciiSignature("FORM") + listOf(-1, -1, -1, -1) +
            asciiSignature("AIFC"),
    ),
    // The wideband kind's opening extends the plain one's,
    // and the newline in each keeps them told apart.
    "audio/amr" to listOf(asciiSignature("#!AMR\n")),
    "audio/amr-wb" to listOf(asciiSignature("#!AMR-WB\n")),
    // Programs name themselves at the opening too, and a
    // claimed program whose bytes name none of these is an
    // error answer, not something to hand an installer or a
    // loader. The ELF opening covers executables, shared
    // libraries and object files alike; the declared type
    // tells those apart. A Windows program or library opens
    // with the DOS letters every such file still carries.
    // A Mac program's magic reads either way round, 32- or
    // 64-bit; the fat-binary magic is left out, as it is
    // also a Java class file's, and the bytes alone cannot
    // say which of the two arrived.
    "application/x-elf" to listOf(listOf(0x7F) + asciiSignature("ELF")),
    "application/vnd.microsoft.portable-executable" to
        listOf(asciiSignature("MZ")),
    "application/x-mach-binary" to listOf(
        listOf(0xFE, 0xED, 0xFA, 0xCE),
        listOf(0xFE, 0xED, 0xFA, 0xCF),
        listOf(0xCE, 0xFA, 0xED, 0xFE),
        listOf(0xCF, 0xFA, 0xED, 0xFE),
    ),
    // Android bytecode, plain and optimised, and a compiled
    // Windows help file.
    "application/vnd.android.dex" to listOf(
        asciiSignature("dex\n"),
        asciiSignature("dey\n"),
    ),
    "application/vnd.ms-htmlhelp" to listOf(asciiSignature("ITSF")),
    // Data files and a model file name themselves too, and
    // a claimed one whose bytes name none of these is an
    // error answer, not a dataset to hand a reader that
    // would fail on it far from the download. The HDF5
    // opening is the one at the very start; a file whose
    // superblock sits further in is refused under its
    // claimed name rather than guessed at, which is the
    // safe side for a download. The Arrow opening carries
    // its two padding NULs, so a text file that merely
    // starts with the word is not claimed as one.
    // An encrypted Parquet file wears PARE where a plain
    // one wears PAR1; both are the same claimed kind.
    "application/vnd.apache.parquet" to listOf(
        asciiSignature("PAR1"),
        asciiSignature("PARE"),
    ),
    "application/vnd.apache.arrow.file" to
        listOf(asciiSignature("ARROW1") + listOf(0, 0)),
    "application/vnd.apache.avro" to
        listOf(asciiSignature("Obj") + listOf(0x01)),
    "application/x-hdf5" to listOf(
        listOf(0x89) + asciiSignature("HDF") +
            listOf(0x0D, 0x0A, 0x1A, 0x0A),
    ),
    "application/x-npy" to
        listOf(listOf(0x93) + asciiSignature("NUMPY")),
    "application/x-gguf" to listOf(asciiSignature("GGUF")),
    // Design files name themselves too, and a claimed one
    // whose bytes name none of these is an error answer, not
    // a scene or drawing to hand an editor that would fail
    // on it far from the download. A binary glTF carries its
    // version after the magic, 1 or 2; the text kind is JSON
    // and is judged by its asset entry above. A Blender
    // file names its pointer size and byte order after
    // the word, in either spelling.
    "model/gltf-binary" to listOf(
        asciiSignature("glTF") + listOf(0x01, 0x00, 0x00, 0x00),
        asciiSignature("glTF") + listOf(0x02, 0x00, 0x00, 0x00),
    ),
    "application/x-blender" to listOf(
        asciiSignature("BLENDER-"),
        asciiSignature("BLENDER_"),
    ),
    // Disk images name themselves at the opening too, and a
    // claimed one whose bytes name none of these is an error
    // answer, not an image to hand a hypervisor or a flashing
    // tool that would fail on it far from the download. The
    // kinds whose name sits elsewhere stay unjudged rather
    // than guessed at: a legacy VHD and a Mac disk image
    // carry theirs in a trailer at the end, and an ISO image
    // names itself tens of kilobytes in, past what is read
    // here. A VMDK descriptor is plain text and likewise
    // stays unjudged; only its binary extent is judged. A
    // VirtualBox image opens with its banner in either the
    // Oracle or the older Sun spelling.
    "application/x-qemu-disk" to listOf(
        asciiSignature("QFI") + listOf(0xFB),
    ),
    "application/x-vhdx" to listOf(asciiSignature("vhdxfile")),
    "application/x-vmdk" to listOf(asciiSignature("KDMV")),
    "application/x-virtualbox-vdi" to listOf(
        asciiSignature("<<< Oracle VM VirtualBox Disk Image >>>"),
        asciiSignature("<<< Sun xVM VirtualBox Disk Image >>>"),
    ),
    "application/x-ewf" to listOf(
        asciiSignature("EVF") + listOf(0x09, 0x0D, 0x0A, 0xFF, 0x00),
    ),
    "application/vnd.android.sparse-image" to listOf(
        listOf(0x3A, 0xFF, 0x26, 0xED),
    ),
    // Two read-only Linux filesystem images, each naming
    // itself in either byte order.
    "application/vnd.squashfs" to listOf(
        asciiSignature("hsqs"),
        asciiSignature("sqsh"),
    ),
    "application/x-cramfs" to listOf(
        listOf(0x45, 0x3D, 0xCD, 0x28),
        listOf(0x28, 0xCD, 0x3D, 0x45),
    ),
    // Ebooks name themselves too, and a claimed one whose
    // bytes name none of these is an error answer, not a
    // book to hand a reader that would fail on it far from
    // the download. A Microsoft Reader book opens with its
    // own letters; a Mobipocket book is judged by the name
    // in its header above, and a DjVu book, named with a
    // picture type, by the signatures with the pictures
    // below. A FictionBook is XML and is judged by its
    // root element with the other XML kinds above.
    "application/x-ms-reader" to listOf(asciiSignature("ITOLITLS")),
    // Scientific and capture files name themselves too, and
    // a claimed one whose bytes name none of these is an
    // error answer, not a dataset or a recording to hand a
    // reader that would fail on it far from the download.
    // A telescope image opens with its first header card
    // whole, value and all, so a text file that merely
    // starts with the word is not claimed as one; it is
    // named with a picture type as often as a plain one,
    // so its signature lives with the pictures below too.
    // A climate dataset names its kind and version in four
    // bytes; the newer kind is a database file inside and
    // shares that family below. A packet capture names its
    // byte order and clock in its magic, either way round;
    // the newer capture kind opens with a section header
    // whose magic reads the same both ways.
    "application/fits" to listOf(
        asciiSignature("SIMPLE  =" + " ".repeat(19) + "T"),
    ),
    "application/x-netcdf" to listOf(
        asciiSignature("CDF") + listOf(0x01),
        asciiSignature("CDF") + listOf(0x02),
        asciiSignature("CDF") + listOf(0x05),
    ),
    "application/vnd.tcpdump.pcap" to listOf(
        listOf(0xA1, 0xB2, 0xC3, 0xD4),
        listOf(0xD4, 0xC3, 0xB2, 0xA1),
        listOf(0xA1, 0xB2, 0x3C, 0x4D),
        listOf(0x4D, 0x3C, 0xB2, 0xA1),
    ),
    "application/x-pcapng" to listOf(
        listOf(0x0A, 0x0D, 0x0D, 0x0A),
    ),
    // Scene files name themselves too, and a claimed one
    // whose bytes name none of these is an error answer,
    // not a scene to hand an editor that would fail on it
    // far from the download. A binary FBX scene opens with
    // its maker's banner, two spaces, a NUL and the DOS
    // end-of-file byte; the text kind opens with its own
    // comment line naming the format, and either spelling
    // is the same claimed kind. A USD scene is one kind in
    // two encodings -- the binary crate naming itself, or
    // the text kind naming itself and its version -- so
    // both openings judge the one family below. A VRML
    // world names its version and encoding in its first
    // line, the draft spelling included. A STEP product
    // model opens with the standard's own number. The
    // scene kinds with no opening of their own stay
    // unjudged rather than guessed at: a mesh in the
    // raw-triangle spelling, and the XML scene kinds,
    // open the way an honest file and an error answer
    // alike can.
    "application/vnd.autodesk.fbx" to listOf(
        asciiSignature("Kaydara FBX Binary  ") +
            listOf(0, 0x1A, 0),
        asciiSignature("; FBX "),
    ),
    "model/vnd.usd" to listOf(
        asciiSignature("PXR-USDC"),
        asciiSignature("#usda "),
    ),
    "model/vrml" to listOf(
        asciiSignature("#VRML V1.0 ascii"),
        asciiSignature("#VRML V2.0 utf8"),
        asciiSignature("#VRML Draft #2 V2.0 utf8"),
    ),
    "application/step" to listOf(asciiSignature("ISO-10303-21;")),
    // A polygon mesh names itself and its encoding in
    // its first two lines, in the text and binary kinds
    // alike, so either line ending is judged whole: a
    // text file that merely starts with the word is not
    // claimed as one.
    "model/ply" to listOf(
        asciiSignature("ply\nformat ascii "),
        asciiSignature("ply\r\nformat ascii "),
        asciiSignature("ply\nformat binary_little_endian "),
        asciiSignature("ply\r\nformat binary_little_endian "),
        asciiSignature("ply\nformat binary_big_endian "),
        asciiSignature("ply\r\nformat binary_big_endian "),
    ),
    // Tracker and chiptune music files name themselves too,
    // and a claimed one whose bytes name none of these is an
    // error answer, not a song to hand a player that would
    // fail on it far from the download. The FastTracker and
    // Impulse Tracker modules and the console sound files
    // open with their own names; a Scream Tracker module is
    // judged by the name past its title above. The oldest
    // tracker kind names itself over a kilobyte in, past
    // what is read here, so it stays unjudged under its own
    // type rather than guessed at.
    "audio/x-xm" to listOf(asciiSignature("Extended Module: ")),
    "audio/x-it" to listOf(asciiSignature("IMPM")),
    "audio/x-nsf" to listOf(asciiSignature("NESM") + listOf(0x1A)),
    "audio/x-spc" to
        listOf(asciiSignature("SNES-SPC700 Sound File Data")),
    "audio/x-vgm" to listOf(asciiSignature("Vgm ")),
    "audio/prs.sid" to listOf(
        asciiSignature("PSID"),
        asciiSignature("RSID"),
    ),
    // The remaining sound kinds name themselves too, and a
    // claimed one whose bytes name none of these is an
    // error answer, not a song to hand a player that would
    // fail on it far from the download. The lossless kinds
    // open with their own names, the older Musepack
    // spelling included; a DSD file names itself at the
    // start or, in the interchange spelling, past its
    // chunk size; the older streaming and workstation
    // kinds name themselves whole; a DTS stream names its
    // byte order and packing in its sync word, either way
    // round; a Dolby Digital stream is judged by its frame
    // header above, not by a signature. A sound kind with
    // no opening of its own -- a raw GSM or Speex stream, a
    // headerless sample dump -- stays unjudged under its
    // own type rather than guessed at.
    "audio/x-wavpack" to listOf(asciiSignature("wvpk")),
    "audio/x-ape" to listOf(asciiSignature("MAC ")),
    "audio/x-musepack" to listOf(
        asciiSignature("MPCK"),
        asciiSignature("MP+"),
    ),
    "audio/x-tta" to listOf(asciiSignature("TTA1")),
    "audio/x-shorten" to listOf(asciiSignature("ajkg")),
    "audio/x-dsf" to listOf(asciiSignature("DSD ")),
    "audio/x-dff" to listOf(
        asciiSignature("FRM8") +
            listOf(-1, -1, -1, -1, -1, -1, -1, -1) +
            asciiSignature("DSD "),
    ),
    "audio/vnd.rn-realaudio" to listOf(
        asciiSignature(".ra") + listOf(0xFD),
    ),
    "audio/basic" to listOf(asciiSignature(".snd")),
    "audio/x-voc" to listOf(
        asciiSignature("Creative Voice File") + listOf(0x1A),
    ),
    "audio/vnd.dts" to listOf(
        listOf(0x7F, 0xFE, 0x80, 0x01),
        listOf(0xFE, 0x7F, 0x01, 0x80),
        listOf(0x1F, 0xFF, 0xE8, 0x00),
        listOf(0xFF, 0x1F, 0x00, 0xE8),
    ),
    "audio/x-caf" to listOf(asciiSignature("caff")),
    // A Wave64 file opens with its first chunk's identifier,
    // whole, where the plain kind opens with its name.
    "audio/x-w64" to listOf(
        listOf(
            0x72, 0x69, 0x66, 0x66, 0x2E, 0x91, 0xCF, 0x11,
            0xA5, 0xD6, 0x28, 0xDB, 0x04, 0xC1, 0x00, 0x00,
        ),
    ),
    // The remaining video kinds name themselves too, and a
    // claimed one whose bytes name none of these is an
    // error answer, not a film to hand a player that would
    // fail on it far from the download. The older broadcast
    // kind opens with its pack header, or with the picture
    // sequence itself when no pack wraps it; a DVD's own
    // files are that kind inside. A RealMedia film names
    // itself and its header size whole, and the raw-frame
    // kind the newer picture codecs travel in names itself
    // and its version. A transport stream is judged by its
    // packet syncs above, not by a signature. The video
    // kinds with no opening of their own stay unjudged
    // rather than guessed at: a broadcast master file may
    // carry a run-in before its first named partition, and
    // a raw picture stream opens with its own data.
    "video/mpeg" to listOf(
        listOf(0x00, 0x00, 0x01, 0xBA),
        listOf(0x00, 0x00, 0x01, 0xB3),
    ),
    "application/vnd.rn-realmedia" to listOf(
        asciiSignature(".RMF") + listOf(0, 0, 0, 0x12, 0, 0),
    ),
    "video/x-ivf" to listOf(
        asciiSignature("DKIF") + listOf(0, 0),
    ),
)

/**
 * The family each known file type belongs to, for judging a
 * declared type against the bytes. Types in one family share
 * an opening the bytes cannot tell apart, so a match inside
 * the family keeps the declared name. The pdf, mp3 and tar
 * families are judged by their own openings above, not by
 * [FILE_SIGNATURES].
 */
private val FILE_KIND_GROUPS: Map<String, String> = mapOf(
    "application/pdf" to "pdf",
    "application/zip" to "application/zip",
    "application/x-zip-compressed" to "application/zip",
    "application/epub+zip" to "application/zip",
    "application/java-archive" to "application/zip",
    "application/vnd.android.package-archive" to "application/zip",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        to "application/zip",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        to "application/zip",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        to "application/zip",
    "application/vnd.oasis.opendocument.text" to "application/zip",
    "application/vnd.oasis.opendocument.spreadsheet" to "application/zip",
    "application/vnd.oasis.opendocument.presentation" to "application/zip",
    // The remaining office kinds are zip archives inside
    // too: macro-bearing and template spellings of the
    // three main kinds, the binary spreadsheet, a drawing
    // and the rest of the open-document family. They share
    // that opening and keep their declared name instead of
    // being renamed a plain archive, and an error body
    // dressed as one is refused instead of landing under
    // its name. The flat open-document spellings are plain
    // XML inside, not an archive, so they stay unjudged.
    "application/vnd.openxmlformats-officedocument.wordprocessingml.template"
        to "application/zip",
    "application/vnd.ms-word.document.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-word.template.macroenabled.12"
        to "application/zip",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.template"
        to "application/zip",
    "application/vnd.ms-excel.sheet.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-excel.template.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-excel.sheet.binary.macroenabled.12"
        to "application/zip",
    "application/vnd.openxmlformats-officedocument.presentationml.template"
        to "application/zip",
    "application/vnd.openxmlformats-officedocument.presentationml.slideshow"
        to "application/zip",
    "application/vnd.ms-powerpoint.presentation.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-powerpoint.template.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-powerpoint.slideshow.macroenabled.12"
        to "application/zip",
    "application/vnd.ms-visio.drawing" to "application/zip",
    "application/vnd.ms-visio.template" to "application/zip",
    "application/vnd.ms-visio.stencil" to "application/zip",
    "application/vnd.oasis.opendocument.graphics" to "application/zip",
    "application/vnd.oasis.opendocument.formula" to "application/zip",
    "application/vnd.oasis.opendocument.chart" to "application/zip",
    "application/vnd.oasis.opendocument.database" to "application/zip",
    "application/vnd.oasis.opendocument.image" to "application/zip",
    "application/vnd.oasis.opendocument.text-template"
        to "application/zip",
    "application/vnd.oasis.opendocument.spreadsheet-template"
        to "application/zip",
    "application/vnd.oasis.opendocument.presentation-template"
        to "application/zip",
    "application/vnd.oasis.opendocument.graphics-template"
        to "application/zip",
    "application/gzip" to "application/gzip",
    "application/x-gzip" to "application/gzip",
    "application/x-7z-compressed" to "application/x-7z-compressed",
    "application/vnd.rar" to "application/vnd.rar",
    "application/x-rar-compressed" to "application/vnd.rar",
    // A comic archive is a zip or a RAR inside, so the two
    // spellings share those openings and keep their name.
    "application/vnd.comicbook+zip" to "application/zip",
    "application/x-cbz" to "application/zip",
    "application/vnd.comicbook-rar" to "application/vnd.rar",
    "application/x-cbr" to "application/vnd.rar",
    "application/msword" to "application/msword",
    "application/vnd.ms-excel" to "application/msword",
    "application/vnd.ms-powerpoint" to "application/msword",
    "audio/mpeg" to "mp3",
    "audio/mp3" to "mp3",
    "audio/wav" to "audio/wav",
    "audio/x-wav" to "audio/wav",
    "audio/wave" to "audio/wav",
    "audio/vnd.wave" to "audio/wav",
    "audio/ogg" to "audio/ogg",
    "video/ogg" to "audio/ogg",
    "application/ogg" to "audio/ogg",
    "audio/flac" to "audio/flac",
    "audio/x-flac" to "audio/flac",
    "audio/mp4" to "audio/mp4",
    "audio/x-m4a" to "audio/mp4",
    "audio/m4a" to "audio/mp4",
    "audio/x-m4b" to "audio/mp4",
    "video/mp4" to "video/mp4",
    "video/x-m4v" to "video/mp4",
    "video/quicktime" to "video/quicktime",
    "video/webm" to "video/webm",
    "audio/webm" to "video/webm",
    "video/x-matroska" to "video/webm",
    "audio/x-matroska" to "video/webm",
    "application/x-tar" to "application/x-tar",
    "application/tar" to "application/x-tar",
    "application/x-bzip2" to "application/x-bzip2",
    "application/x-bzip" to "application/x-bzip2",
    "application/bzip2" to "application/x-bzip2",
    "application/x-xz" to "application/x-xz",
    "application/xz" to "application/x-xz",
    "application/zstd" to "application/zstd",
    "application/x-zstd" to "application/zstd",
    "application/x-lz4" to "application/x-lz4",
    "application/lz4" to "application/x-lz4",
    "audio/midi" to "audio/midi",
    "audio/x-midi" to "audio/midi",
    "audio/mid" to "audio/midi",
    "video/x-msvideo" to "video/x-msvideo",
    "video/avi" to "video/x-msvideo",
    "application/x-troff-msvideo" to "video/x-msvideo",
    "video/x-ms-asf" to "video/x-ms-asf",
    "video/x-ms-wmv" to "video/x-ms-asf",
    "video/x-ms-wm" to "video/x-ms-asf",
    "audio/x-ms-wma" to "video/x-ms-asf",
    "video/x-flv" to "video/x-flv",
    "video/flv" to "video/x-flv",
    "video/3gpp" to "video/3gpp",
    "audio/3gpp" to "video/3gpp",
    "video/3gpp2" to "video/3gpp2",
    "audio/3gpp2" to "video/3gpp2",
    "font/woff" to "font/woff",
    "application/font-woff" to "font/woff",
    "application/x-font-woff" to "font/woff",
    "font/woff2" to "font/woff2",
    "application/font-woff2" to "font/woff2",
    "application/x-font-woff2" to "font/woff2",
    "font/ttf" to "font/ttf",
    "application/x-font-ttf" to "font/ttf",
    "application/x-font-truetype" to "font/ttf",
    // A collection of fonts shares the TrueType opening
    // above, so it keeps its declared name instead of
    // being renamed a single font.
    "font/collection" to "font/ttf",
    "application/x-font-ttc" to "font/ttf",
    "font/otf" to "font/otf",
    "application/x-font-otf" to "font/otf",
    "application/x-font-opentype" to "font/otf",
    // The generic font spellings name either kind, so
    // they are judged against both openings above; bytes
    // naming one kind take that kind, and an error body
    // dressed as a font is refused.
    "font/sfnt" to "font/sfnt",
    "application/font-sfnt" to "font/sfnt",
    "application/x-font-sfnt" to "font/sfnt",
    // The spellings the older font kinds arrive under
    // share the one opening, so the declared name is kept.
    "application/x-font-pcf" to "application/x-font-pcf",
    "application/font-pcf" to "application/x-font-pcf",
    "font/pcf" to "application/x-font-pcf",
    "application/x-font-bdf" to "application/x-font-bdf",
    "application/font-bdf" to "application/x-font-bdf",
    "font/bdf" to "application/x-font-bdf",
    "application/x-font-type1" to
        "application/x-font-type1",
    "application/font-type1" to "application/x-font-type1",
    "font/type1" to "application/x-font-type1",
    "application/x-font-linux-psf" to
        "application/x-font-linux-psf",
    "application/font-linux-psf" to
        "application/x-font-linux-psf",
    "font/psf" to "application/x-font-linux-psf",
    "application/rtf" to "application/rtf",
    "text/rtf" to "application/rtf",
    "application/x-rtf" to "application/rtf",
    "application/postscript" to "application/postscript",
    "application/x-postscript" to "application/postscript",
    "application/eps" to "application/postscript",
    "application/x-eps" to "application/postscript",
    "application/vnd.sqlite3" to "application/vnd.sqlite3",
    "application/x-sqlite3" to "application/vnd.sqlite3",
    "application/sqlite3" to "application/vnd.sqlite3",
    "application/x-sqlite" to "application/vnd.sqlite3",
    "application/sqlite" to "application/vnd.sqlite3",
    "application/wasm" to "application/wasm",
    "application/vnd.ms-cab-compressed" to
        "application/vnd.ms-cab-compressed",
    "application/x-cab-compressed" to
        "application/vnd.ms-cab-compressed",
    "application/x-rpm" to "application/x-rpm",
    "application/rpm" to "application/x-rpm",
    "application/x-redhat-package-manager" to "application/x-rpm",
    // A Debian package is an ar archive, so the two share
    // one opening and the declared name is kept.
    "application/x-archive" to "application/x-archive",
    "application/vnd.debian.binary-package" to
        "application/x-archive",
    "application/x-deb" to "application/x-archive",
    "audio/x-aiff" to "audio/x-aiff",
    "audio/aiff" to "audio/x-aiff",
    "audio/amr" to "audio/amr",
    "audio/amr-wb" to "audio/amr-wb",
    "audio/aac" to "aac",
    "audio/x-aac" to "aac",
    "application/x-elf" to "application/x-elf",
    "application/x-object" to "application/x-elf",
    "application/x-sharedlib" to "application/x-elf",
    "application/x-pie-executable" to "application/x-elf",
    "application/vnd.microsoft.portable-executable" to
        "application/vnd.microsoft.portable-executable",
    "application/x-msdos-program" to
        "application/vnd.microsoft.portable-executable",
    "application/x-ms-dos-executable" to
        "application/vnd.microsoft.portable-executable",
    // The generic download type some servers use for a
    // Windows program is left unjudged: it is also sent for
    // installer packages, whose bytes are the compound-file
    // kind below, and judging it as a program would rename
    // those. The plain executable type is left out for the
    // same reason in the other direction: a script wearing
    // it opens with its interpreter line, not a program
    // magic, and refusing it would lose a real download.
    "application/x-mach-binary" to "application/x-mach-binary",
    "application/vnd.android.dex" to "application/vnd.android.dex",
    "application/x-dex" to "application/vnd.android.dex",
    "application/vnd.ms-htmlhelp" to "application/vnd.ms-htmlhelp",
    // A Windows installer package and an Outlook message
    // are compound files inside, like the legacy Office
    // documents above, so they share that opening and keep
    // their declared name instead of being renamed a
    // document.
    "application/x-msi" to "application/msword",
    "application/vnd.ms-installer" to "application/msword",
    "application/vnd.ms-outlook" to "application/msword",
    "application/vnd.apache.parquet" to
        "application/vnd.apache.parquet",
    "application/parquet" to "application/vnd.apache.parquet",
    "application/x-parquet" to "application/vnd.apache.parquet",
    // Only the Arrow file kind is judged: the stream kind
    // opens with a message length, not this magic, and a
    // Feather file may be the older format inside, so both
    // of those declared names stay unjudged rather than
    // risk refusing an honest download.
    "application/vnd.apache.arrow.file" to
        "application/vnd.apache.arrow.file",
    "application/vnd.apache.avro" to "application/vnd.apache.avro",
    "application/avro" to "application/vnd.apache.avro",
    "application/x-avro" to "application/vnd.apache.avro",
    "application/x-hdf5" to "application/x-hdf5",
    "application/vnd.hdfgroup.hdf5" to "application/x-hdf5",
    "application/hdf5" to "application/x-hdf5",
    "application/x-npy" to "application/x-npy",
    "application/x-gguf" to "application/x-gguf",
    "model/gltf-binary" to "model/gltf-binary",
    // The JSON spelling of the same scene is judged by
    // its asset entry above; its alias spelling shares
    // that opening, so the declared name is kept.
    "model/gltf+json" to "model/gltf+json",
    "application/gltf+json" to "model/gltf+json",
    "application/x-blender" to "application/x-blender",
    // A Photoshop document and the DWG and DXF drawings
    // are named with picture types, so their openings are
    // judged with the pictures below; these spellings are
    // the ones that arrive as plain downloads, and they
    // share the family so the declared name is kept.
    "image/vnd.adobe.photoshop" to "image/vnd.adobe.photoshop",
    "application/x-photoshop" to "image/vnd.adobe.photoshop",
    "application/photoshop" to "image/vnd.adobe.photoshop",
    "image/vnd.dwg" to "image/vnd.dwg",
    "application/acad" to "image/vnd.dwg",
    "application/x-acad" to "image/vnd.dwg",
    "application/dwg" to "image/vnd.dwg",
    "application/x-dwg" to "image/vnd.dwg",
    "image/vnd.dxf" to "image/vnd.dxf",
    "image/x-dxf" to "image/vnd.dxf",
    "application/dxf" to "image/vnd.dxf",
    "application/x-dxf" to "image/vnd.dxf",
    "application/x-qemu-disk" to "application/x-qemu-disk",
    "application/x-qcow2" to "application/x-qemu-disk",
    "application/x-vhdx" to "application/x-vhdx",
    "application/x-vmdk" to "application/x-vmdk",
    "application/vnd.vmware.vmdk" to "application/x-vmdk",
    "application/x-virtualbox-vdi" to
        "application/x-virtualbox-vdi",
    "application/x-vdi" to "application/x-virtualbox-vdi",
    "application/x-ewf" to "application/x-ewf",
    "application/vnd.android.sparse-image" to
        "application/vnd.android.sparse-image",
    "application/x-android-sparse-image" to
        "application/vnd.android.sparse-image",
    "application/vnd.squashfs" to "application/vnd.squashfs",
    "application/x-squashfs" to "application/vnd.squashfs",
    "application/x-cramfs" to "application/x-cramfs",
    // Amazon's spellings of a Mobipocket book share its
    // header name, so the declared one is kept.
    "application/x-mobipocket-ebook" to
        "application/x-mobipocket-ebook",
    "application/vnd.amazon.ebook" to
        "application/x-mobipocket-ebook",
    "application/vnd.amazon.mobi8-ebook" to
        "application/x-mobipocket-ebook",
    "application/x-ms-reader" to "application/x-ms-reader",
    // A DjVu book is named with a picture type, so its
    // signature lives with the pictures below; these
    // spellings are the ones that arrive as plain
    // downloads, and they share the family so the declared
    // name is kept.
    "image/vnd.djvu" to "image/vnd.djvu",
    "application/x-djvu" to "image/vnd.djvu",
    "application/djvu" to "image/vnd.djvu",
    "application/dicom" to "application/dicom",
    "application/x-dicom" to "application/dicom",
    // A telescope image is named with a picture type as
    // often as a plain one; the two spellings share the
    // opening and keep whichever name arrived.
    "application/fits" to "application/fits",
    "image/fits" to "application/fits",
    // The newer climate dataset is a database file inside,
    // so the two share that opening and the declared name
    // is kept instead of renaming the dataset a database.
    "application/x-netcdf" to "application/x-hdf5",
    "application/netcdf" to "application/x-hdf5",
    "application/vnd.tcpdump.pcap" to
        "application/vnd.tcpdump.pcap",
    "application/x-pcap" to "application/vnd.tcpdump.pcap",
    "application/pcap" to "application/vnd.tcpdump.pcap",
    "application/x-pcapng" to "application/x-pcapng",
    "application/vnd.tcpdump.pcapng" to "application/x-pcapng",
    "application/x-nifti" to "application/x-nifti",
    // The spellings a scene file arrives under share the
    // one opening, so the declared name is kept: FBX has
    // no registered type and travels under several, a USD
    // scene's text and binary spellings are the one kind
    // in two encodings, and a VRML world still arrives
    // under its older world type.
    "application/vnd.autodesk.fbx" to
        "application/vnd.autodesk.fbx",
    "model/x-fbx" to "application/vnd.autodesk.fbx",
    "application/fbx" to "application/vnd.autodesk.fbx",
    "application/x.autodesk.fbx" to
        "application/vnd.autodesk.fbx",
    "model/vnd.usd" to "model/vnd.usd",
    "model/vnd.usda" to "model/vnd.usd",
    "model/vnd.usdc" to "model/vnd.usd",
    "model/vrml" to "model/vrml",
    "x-world/x-vrml" to "model/vrml",
    "application/x-cc3d" to "model/vrml",
    "application/step" to "application/step",
    "model/step" to "application/step",
    "application/x-step" to "application/step",
    "model/ply" to "model/ply",
    "model/x-ply" to "model/ply",
    "application/x-ply" to "model/ply",
    "model/vnd.collada+xml" to "model/vnd.collada+xml",
    "model/collada+xml" to "model/vnd.collada+xml",
    "application/vnd.collada+xml" to "model/vnd.collada+xml",
    "model/x3d+xml" to "model/x3d+xml",
    "application/x3d+xml" to "model/x3d+xml",
    "model/x3d" to "model/x3d+xml",
    // A packaged scene and a 3D-printing model are zip
    // archives inside, so they share that opening and
    // keep their declared name instead of being renamed
    // a plain archive.
    "model/vnd.usdz+zip" to "application/zip",
    "model/3mf" to "application/zip",
    // A calendar and a contact card name themselves in
    // their first line above, not by a signature; the
    // spellings each arrives under share that line, so
    // the declared name is kept.
    "text/calendar" to "text/calendar",
    "text/x-vcalendar" to "text/calendar",
    "application/ics" to "text/calendar",
    "text/vcard" to "text/vcard",
    "text/x-vcard" to "text/vcard",
    "text/directory" to "text/vcard",
    // Subtitles and a playlist name themselves in their
    // first line above, not by a signature; the spellings
    // each arrives under share that line, so the declared
    // name is kept — an HLS playlist keeps its own name
    // rather than being renamed a plain playlist.
    "text/vtt" to "text/vtt",
    "text/x-ssa" to "text/x-ssa",
    "text/x-ass" to "text/x-ssa",
    "application/x-ass" to "text/x-ssa",
    "audio/x-mpegurl" to "audio/x-mpegurl",
    "audio/mpegurl" to "audio/x-mpegurl",
    "application/x-mpegurl" to "audio/x-mpegurl",
    "application/vnd.apple.mpegurl" to "audio/x-mpegurl",
    // The spellings a tracker or chiptune file arrives under
    // share the one opening, so the declared name is kept; a
    // compressed chiptune log is a gzip file inside, so it
    // shares that opening and keeps its declared name instead
    // of being renamed a plain archive.
    "audio/x-xm" to "audio/x-xm",
    "audio/x-it" to "audio/x-it",
    "audio/x-s3m" to "audio/x-s3m",
    "audio/x-nsf" to "audio/x-nsf",
    "audio/x-spc" to "audio/x-spc",
    "audio/x-vgm" to "audio/x-vgm",
    "audio/x-vgz" to "application/gzip",
    "audio/prs.sid" to "audio/prs.sid",
    "audio/x-sid" to "audio/prs.sid",
    // The spellings the remaining archive kinds arrive
    // under share the one opening, so the declared name is
    // kept; an ACE or LHA archive names itself past its
    // header fields above, not by a signature.
    "application/x-lzip" to "application/x-lzip",
    "application/lzip" to "application/x-lzip",
    "application/x-lzop" to "application/x-lzop",
    "application/x-bzip3" to "application/x-bzip3",
    "application/x-snappy-framed" to
        "application/x-snappy-framed",
    "application/snappy-framed" to
        "application/x-snappy-framed",
    "application/x-arj" to "application/x-arj",
    "application/arj" to "application/x-arj",
    "application/x-ace-compressed" to
        "application/x-ace-compressed",
    "application/x-ace" to "application/x-ace-compressed",
    "application/x-lzh-compressed" to
        "application/x-lzh-compressed",
    "application/x-lha" to "application/x-lzh-compressed",
    "application/x-lzh" to "application/x-lzh-compressed",
    "application/x-compress" to "application/x-compress",
    "application/x-cpio" to "application/x-cpio",
    "application/cpio" to "application/x-cpio",
    // The spellings the remaining sound kinds arrive under
    // share the one opening, so the declared name is kept;
    // a Dolby Digital stream names itself in its frame
    // header above, not by a signature.
    "audio/x-wavpack" to "audio/x-wavpack",
    "audio/wavpack" to "audio/x-wavpack",
    "audio/x-ape" to "audio/x-ape",
    "audio/ape" to "audio/x-ape",
    "audio/x-musepack" to "audio/x-musepack",
    "audio/musepack" to "audio/x-musepack",
    "audio/x-tta" to "audio/x-tta",
    "audio/x-shorten" to "audio/x-shorten",
    "audio/x-dsf" to "audio/x-dsf",
    "audio/dsf" to "audio/x-dsf",
    "audio/x-dff" to "audio/x-dff",
    "audio/dff" to "audio/x-dff",
    "audio/vnd.rn-realaudio" to "audio/vnd.rn-realaudio",
    "audio/x-pn-realaudio" to "audio/vnd.rn-realaudio",
    "audio/x-realaudio" to "audio/vnd.rn-realaudio",
    "audio/basic" to "audio/basic",
    "audio/x-au" to "audio/basic",
    "audio/au" to "audio/basic",
    "audio/x-voc" to "audio/x-voc",
    "audio/ac3" to "ac3",
    "audio/vnd.dolby.dd-raw" to "ac3",
    "audio/vnd.dts" to "audio/vnd.dts",
    "audio/x-dts" to "audio/vnd.dts",
    "audio/dts" to "audio/vnd.dts",
    "audio/x-caf" to "audio/x-caf",
    "audio/x-w64" to "audio/x-w64",
    // The spellings the remaining video kinds arrive under
    // share the one opening, so the declared name is kept:
    // a DVD file is the broadcast kind inside, a camcorder
    // stream is a transport stream with timestamps, and
    // the Flash spellings are the MP4 family by brand. A
    // RealMedia metafile is plain text pointing at the
    // film, not the film, so its type stays unjudged.
    "video/mpeg" to "video/mpeg",
    "video/x-mpeg" to "video/mpeg",
    "video/mpg" to "video/mpeg",
    "video/x-vob" to "video/mpeg",
    "video/dvd" to "video/mpeg",
    "video/mp2t" to "video/mp2t",
    "video/x-mpegts" to "video/mp2t",
    "video/mpegts" to "video/mp2t",
    "video/x-m2ts" to "video/mp2t",
    "video/m2ts" to "video/mp2t",
    "application/vnd.rn-realmedia" to
        "application/vnd.rn-realmedia",
    "video/vnd.rn-realvideo" to
        "application/vnd.rn-realmedia",
    "video/x-pn-realvideo" to
        "application/vnd.rn-realmedia",
    "video/x-ivf" to "video/x-ivf",
    "video/ivf" to "video/x-ivf",
    "video/x-f4v" to "video/mp4",
    "audio/x-f4a" to "audio/mp4",
    // The remaining package kinds are a known archive
    // inside, so they share that opening and keep their
    // declared name instead of being renamed a plain
    // archive: a Python wheel, a browser add-on, a
    // Windows app package or bundle, an editor extension
    // and a .NET package are zip archives inside, a Java
    // archive under its other spelling likewise, and a
    // Snap package is a read-only filesystem image
    // inside. A Mac installer archive, a browser
    // extension package and a portable Linux app name
    // themselves above; the spellings each arrives under
    // share that opening, so the declared name is kept.
    "application/x-wheel+zip" to "application/zip",
    "application/x-xpinstall" to "application/zip",
    "application/msix" to "application/zip",
    "application/appx" to "application/zip",
    "application/msixbundle" to "application/zip",
    "application/appxbundle" to "application/zip",
    "application/x-vsix" to "application/zip",
    "application/x-nupkg" to "application/zip",
    "application/x-java-archive" to "application/zip",
    "application/vnd.snap" to "application/vnd.squashfs",
    "application/x-snap" to "application/vnd.squashfs",
    "application/x-xar" to "application/x-xar",
    "application/x-chrome-extension" to
        "application/x-chrome-extension",
    "application/vnd.appimage" to "application/vnd.appimage",
    "application/x-appimage" to "application/vnd.appimage",
    // The spellings the map and route kinds arrive under
    // share the one opening, so the declared name is kept:
    // the XML kinds name themselves in their root element
    // and the JSON kind in its top-level type, judged
    // above, while the zipped map kind is a zip archive
    // inside and shares that opening.
    "application/vnd.google-earth.kml+xml" to
        "application/vnd.google-earth.kml+xml",
    "application/vnd.google-earth.kml" to
        "application/vnd.google-earth.kml+xml",
    "application/x-kml" to "application/vnd.google-earth.kml+xml",
    "application/vnd.google-earth.kmz" to "application/zip",
    "application/vnd.google-earth.kmz+xml" to "application/zip",
    "application/x-kmz" to "application/zip",
    "application/gpx+xml" to "application/gpx+xml",
    "application/gpx" to "application/gpx+xml",
    "application/x-gpx+xml" to "application/gpx+xml",
    "application/vnd.garmin.tcx+xml" to
        "application/vnd.garmin.tcx+xml",
    "application/x-osm+xml" to "application/x-osm+xml",
    "application/geo+json" to "application/geo+json",
    "application/vnd.geo+json" to "application/geo+json",
    "text/geo+json" to "application/geo+json",
    // The spellings the torrent kind arrives under share
    // the one opening, judged above, so the declared name
    // is kept.
    "application/x-bittorrent" to "application/x-bittorrent",
    "application/x-torrent" to "application/x-bittorrent",
    "application/torrent" to "application/x-bittorrent",
    // The spellings a certificate or key file arrives
    // under share the one opening, judged above, so the
    // declared name is kept. The binary spellings stay
    // unjudged, as their opening names nothing.
    "application/x-pem-file" to "application/x-pem-file",
    "application/pem-certificate-chain" to
        "application/x-pem-file",
    "application/x-pem-certificate" to "application/x-pem-file",
    // The spellings a feed file arrives under share the
    // one root element, judged above, so the declared
    // name is kept; the RDF spelling of a feed shares
    // the family, as its root is the older feed opening.
    "application/rss+xml" to "application/rss+xml",
    "application/x-rss+xml" to "application/rss+xml",
    "text/rss+xml" to "application/rss+xml",
    "application/rdf+xml" to "application/rss+xml",
    "application/atom+xml" to "application/atom+xml",
    "application/x-atom+xml" to "application/atom+xml",
    "application/x-opml+xml" to "application/x-opml+xml",
    "application/x-opml" to "application/x-opml+xml",
    "text/x-opml" to "application/x-opml+xml",
    // The spellings a streaming manifest, a timed-text or
    // presentation file, and a score arrive under share
    // the one root element, judged above, so the declared
    // name is kept. A compressed score is a zip archive
    // inside and shares that opening instead, as its type
    // without the XML suffix says.
    "application/dash+xml" to "application/dash+xml",
    "video/vnd.mpeg.dash.mpd" to "application/dash+xml",
    "application/ttml+xml" to "application/ttml+xml",
    "application/x-ttml+xml" to "application/ttml+xml",
    "application/smil+xml" to "application/smil+xml",
    "application/smil" to "application/smil+xml",
    "application/vnd.recordare.musicxml+xml" to
        "application/vnd.recordare.musicxml+xml",
    "application/musicxml+xml" to
        "application/vnd.recordare.musicxml+xml",
    "application/x-musicxml+xml" to
        "application/vnd.recordare.musicxml+xml",
    "application/vnd.recordare.musicxml" to "application/zip",
    // The spellings a maths, text-edition or accounts
    // document arrives under share the one root element,
    // judged above, so the declared name is kept. A text
    // edition names itself by either of its two roots, a
    // single text or a corpus of them, under the one kind.
    "application/mathml+xml" to "application/mathml+xml",
    "application/mathml-content+xml" to
        "application/mathml+xml",
    "application/mathml-presentation+xml" to
        "application/mathml+xml",
    "application/tei+xml" to "application/tei+xml",
    "application/x-tei+xml" to "application/tei+xml",
    "application/xbrl+xml" to "application/xbrl+xml",
    "application/x-xbrl+xml" to "application/xbrl+xml",
    // The spellings an ebook package, navigation or book
    // file arrives under share the one root element,
    // judged above, so the declared name is kept.
    "application/oebps-package+xml" to
        "application/oebps-package+xml",
    "application/opf+xml" to
        "application/oebps-package+xml",
    "application/x-dtbncx+xml" to
        "application/x-dtbncx+xml",
    "application/x-fictionbook+xml" to
        "application/x-fictionbook+xml",
    "application/fictionbook+xml" to
        "application/x-fictionbook+xml",
    // The spellings a stylesheet or service description
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/xslt+xml" to "application/xslt+xml",
    "application/x-xslt+xml" to "application/xslt+xml",
    "text/xsl" to "application/xslt+xml",
    "application/wsdl+xml" to "application/wsdl+xml",
    "application/x-wsdl+xml" to "application/wsdl+xml",
    // The spellings a query result, a discovery document
    // or sign-in metadata arrives under share the one
    // root element, judged above, so the declared name
    // is kept.
    "application/sparql-results+xml" to
        "application/sparql-results+xml",
    "application/x-sparql-results+xml" to
        "application/sparql-results+xml",
    "application/xrd+xml" to "application/xrd+xml",
    "application/x-xrd+xml" to "application/xrd+xml",
    "application/samlmetadata+xml" to
        "application/samlmetadata+xml",
    "application/x-samlmetadata+xml" to
        "application/samlmetadata+xml",
    // The spellings a presence, contact-list, list-service
    // or watcher-list document arrives under share the one
    // root element, judged above, so the declared name is
    // kept.
    "application/pidf+xml" to "application/pidf+xml",
    "application/x-pidf+xml" to "application/pidf+xml",
    "application/resource-lists+xml" to
        "application/resource-lists+xml",
    "application/x-resource-lists+xml" to
        "application/resource-lists+xml",
    "application/rls-services+xml" to
        "application/rls-services+xml",
    "application/x-rls-services+xml" to
        "application/rls-services+xml",
    "application/watcherinfo+xml" to
        "application/watcherinfo+xml",
    "application/x-watcherinfo+xml" to
        "application/watcherinfo+xml",
    // The spellings a conference-state, dialog-state,
    // registration-state or contact-list change document
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/conference-info+xml" to
        "application/conference-info+xml",
    "application/x-conference-info+xml" to
        "application/conference-info+xml",
    "application/dialog-info+xml" to
        "application/dialog-info+xml",
    "application/x-dialog-info+xml" to
        "application/dialog-info+xml",
    "application/reginfo+xml" to
        "application/reginfo+xml",
    "application/x-reginfo+xml" to
        "application/reginfo+xml",
    "application/xcap-diff+xml" to
        "application/xcap-diff+xml",
    "application/x-xcap-diff+xml" to
        "application/xcap-diff+xml",
    // The spellings a speech document, speech grammar,
    // pronunciation lexicon or voice dialog arrives under
    // share the one root element, judged above, so the
    // declared name is kept.
    "application/ssml+xml" to "application/ssml+xml",
    "application/x-ssml+xml" to "application/ssml+xml",
    "application/srgs+xml" to "application/srgs+xml",
    "application/x-srgs+xml" to "application/srgs+xml",
    "application/pls+xml" to "application/pls+xml",
    "application/x-pls+xml" to "application/pls+xml",
    "application/voicexml+xml" to
        "application/voicexml+xml",
    "application/x-voicexml+xml" to
        "application/voicexml+xml",
    // The spellings an emotion, pen-ink, interpretation
    // or call-control document arrives under share the
    // one root element, judged above, so the declared
    // name is kept.
    "application/emotionml+xml" to
        "application/emotionml+xml",
    "application/x-emotionml+xml" to
        "application/emotionml+xml",
    "application/inkml+xml" to "application/inkml+xml",
    "application/x-inkml+xml" to "application/inkml+xml",
    "application/emma+xml" to "application/emma+xml",
    "application/x-emma+xml" to "application/emma+xml",
    "application/ccxml+xml" to "application/ccxml+xml",
    "application/x-ccxml+xml" to "application/ccxml+xml",
    // The spellings a contact-card, calendar, download-list
    // or mount document arrives under share the one root
    // element, judged above, so the declared name is kept.
    "application/vcard+xml" to "application/vcard+xml",
    "application/x-vcard+xml" to "application/vcard+xml",
    "application/calendar+xml" to
        "application/calendar+xml",
    "application/x-calendar+xml" to
        "application/calendar+xml",
    "application/metalink4+xml" to
        "application/metalink4+xml",
    "application/x-metalink4+xml" to
        "application/metalink4+xml",
    "application/davmount+xml" to
        "application/davmount+xml",
    "application/x-davmount+xml" to
        "application/davmount+xml",
    // The spellings a library description, package
    // description, authority record or systems-biology
    // model arrives under share the one root element,
    // judged above, so the declared name is kept.
    "application/mods+xml" to "application/mods+xml",
    "application/x-mods+xml" to "application/mods+xml",
    "application/mets+xml" to "application/mets+xml",
    "application/x-mets+xml" to "application/mets+xml",
    "application/mads+xml" to "application/mads+xml",
    "application/x-mads+xml" to "application/mads+xml",
    "application/sbml+xml" to "application/sbml+xml",
    "application/x-sbml+xml" to "application/sbml+xml",
    // The spellings a playlist, preservation record,
    // ontology or bookmark list arrives under share the
    // one root element, judged above, so the declared
    // name is kept.
    "application/xspf+xml" to "application/xspf+xml",
    "application/x-xspf+xml" to "application/xspf+xml",
    "application/premis+xml" to "application/premis+xml",
    "application/x-premis+xml" to "application/premis+xml",
    "application/owl+xml" to "application/owl+xml",
    "application/x-owl+xml" to "application/owl+xml",
    "application/xbel+xml" to "application/xbel+xml",
    "application/x-xbel+xml" to "application/xbel+xml",
    // The spellings a localisation bundle, translation
    // memory, archive description or music encoding
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/xliff+xml" to "application/xliff+xml",
    "application/x-xliff+xml" to "application/xliff+xml",
    "application/tmx+xml" to "application/tmx+xml",
    "application/x-tmx+xml" to "application/tmx+xml",
    "application/ead+xml" to "application/ead+xml",
    "application/x-ead+xml" to "application/ead+xml",
    "application/mei+xml" to "application/mei+xml",
    "application/x-mei+xml" to "application/mei+xml",
    // The spellings a simulation experiment, evolutionary
    // record, phylogeny or mathematical document arrives
    // under share the one root element, judged above, so
    // the declared name is kept.
    "application/sedml+xml" to "application/sedml+xml",
    "application/x-sedml+xml" to "application/sedml+xml",
    "application/nexml+xml" to "application/nexml+xml",
    "application/x-nexml+xml" to "application/nexml+xml",
    "application/phyloxml+xml" to
        "application/phyloxml+xml",
    "application/x-phyloxml+xml" to
        "application/phyloxml+xml",
    "application/omdoc+xml" to "application/omdoc+xml",
    "application/x-omdoc+xml" to "application/omdoc+xml",
    // The spellings a search response, capabilities
    // document, presence update or call script arrives
    // under share the one root element, judged above, so
    // the declared name is kept.
    "application/sru+xml" to "application/sru+xml",
    "application/x-sru+xml" to "application/sru+xml",
    "application/xcap-caps+xml" to
        "application/xcap-caps+xml",
    "application/x-xcap-caps+xml" to
        "application/xcap-caps+xml",
    "application/pidf-diff+xml" to
        "application/pidf-diff+xml",
    "application/x-pidf-diff+xml" to
        "application/pidf-diff+xml",
    "application/cpl+xml" to "application/cpl+xml",
    "application/x-cpl+xml" to "application/cpl+xml",
    // The spellings a service message, discovery
    // document, standards draft or registry message
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/soap+xml" to "application/soap+xml",
    "application/x-soap+xml" to "application/soap+xml",
    "application/rsd+xml" to "application/rsd+xml",
    "application/x-rsd+xml" to "application/rsd+xml",
    "application/rfc+xml" to "application/rfc+xml",
    "application/x-rfc+xml" to "application/rfc+xml",
    "application/epp+xml" to "application/epp+xml",
    "application/x-epp+xml" to "application/epp+xml",
    // The spellings an encrypted document, trust list,
    // map style or sync document arrives under share
    // the one root element, judged above, so the
    // declared name is kept.
    "application/xenc+xml" to "application/xenc+xml",
    "application/x-xenc+xml" to "application/xenc+xml",
    "application/vnd.etsi.tsl+xml" to
        "application/vnd.etsi.tsl+xml",
    "application/tsl+xml" to
        "application/vnd.etsi.tsl+xml",
    "application/vnd.ogc.sld+xml" to
        "application/vnd.ogc.sld+xml",
    "application/sld+xml" to
        "application/vnd.ogc.sld+xml",
    "application/vnd.syncml+xml" to
        "application/vnd.syncml+xml",
    "application/syncml+xml" to
        "application/vnd.syncml+xml",
    // The spellings a news item, concept item, package
    // item or planning item arrives under share the one
    // root element, judged above, so the declared name
    // is kept.
    "application/vnd.iptc.g2.newsitem+xml" to
        "application/vnd.iptc.g2.newsitem+xml",
    "application/newsitem+xml" to
        "application/vnd.iptc.g2.newsitem+xml",
    "application/vnd.iptc.g2.conceptitem+xml" to
        "application/vnd.iptc.g2.conceptitem+xml",
    "application/conceptitem+xml" to
        "application/vnd.iptc.g2.conceptitem+xml",
    "application/vnd.iptc.g2.packageitem+xml" to
        "application/vnd.iptc.g2.packageitem+xml",
    "application/packageitem+xml" to
        "application/vnd.iptc.g2.packageitem+xml",
    "application/vnd.iptc.g2.planningitem+xml" to
        "application/vnd.iptc.g2.planningitem+xml",
    "application/planningitem+xml" to
        "application/vnd.iptc.g2.planningitem+xml",
    // The spellings a category document, service
    // document, knowledge item or map-service
    // capabilities document arrives under share the one
    // root element, judged above, so the declared name
    // is kept.
    "application/atomcat+xml" to "application/atomcat+xml",
    "application/x-atomcat+xml" to
        "application/atomcat+xml",
    "application/atomsvc+xml" to "application/atomsvc+xml",
    "application/x-atomsvc+xml" to
        "application/atomsvc+xml",
    "application/vnd.iptc.g2.knowledgeitem+xml" to
        "application/vnd.iptc.g2.knowledgeitem+xml",
    "application/knowledgeitem+xml" to
        "application/vnd.iptc.g2.knowledgeitem+xml",
    "application/vnd.ogc.wms_xml" to
        "application/vnd.ogc.wms_xml",
    "application/wms+xml" to
        "application/vnd.ogc.wms_xml",
    // The spellings a wireless page, user-interface
    // document, property list or word-processor document
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "text/vnd.wap.wml" to "text/vnd.wap.wml",
    "application/vnd.wap.wml+xml" to "text/vnd.wap.wml",
    "application/vnd.mozilla.xul+xml" to
        "application/vnd.mozilla.xul+xml",
    "application/x-xul+xml" to
        "application/vnd.mozilla.xul+xml",
    "application/x-plist" to "application/x-plist",
    "application/plist" to "application/x-plist",
    "application/x-abiword" to "application/x-abiword",
    "application/abiword" to "application/x-abiword",
    // The spellings an interface definition, form
    // definition, mind map or diagram arrives under
    // share the one root element, judged above, so the
    // declared name is kept.
    "application/x-glade" to "application/x-glade",
    "application/x-glade+xml" to "application/x-glade",
    "application/x-designer" to "application/x-designer",
    "application/x-qt-designer" to
        "application/x-designer",
    "application/x-freemind" to "application/x-freemind",
    "application/freemind" to "application/x-freemind",
    "application/x-dia-diagram" to
        "application/x-dia-diagram",
    "application/x-dia" to "application/x-dia-diagram",
    // The spellings a feature collection, feature-service
    // document, coverage-service document or map-service
    // error arrives under share the one root element,
    // judged above, so the declared name is kept.
    "application/vnd.ogc.gml+xml" to
        "application/vnd.ogc.gml+xml",
    "application/gml+xml" to
        "application/vnd.ogc.gml+xml",
    "application/vnd.ogc.wfs_xml" to
        "application/vnd.ogc.wfs_xml",
    "application/wfs+xml" to
        "application/vnd.ogc.wfs_xml",
    "application/vnd.ogc.wcs_xml" to
        "application/vnd.ogc.wcs_xml",
    "application/wcs+xml" to
        "application/vnd.ogc.wcs_xml",
    "application/vnd.ogc.se_xml" to
        "application/vnd.ogc.se_xml",
    "application/ogc-se+xml" to
        "application/vnd.ogc.se_xml",
    // The spellings a graph, chemistry, DAISY-book or
    // form document arrives under share the one root
    // element, judged above, so the declared name is
    // kept.
    "application/graphml+xml" to
        "application/graphml+xml",
    "application/x-graphml+xml" to
        "application/graphml+xml",
    "chemical/x-cml" to "chemical/x-cml",
    "application/cml+xml" to "chemical/x-cml",
    "application/x-dtbook+xml" to
        "application/x-dtbook+xml",
    "application/dtbook+xml" to
        "application/x-dtbook+xml",
    "application/vnd.adobe.xdp+xml" to
        "application/vnd.adobe.xdp+xml",
    "application/xdp+xml" to
        "application/vnd.adobe.xdp+xml",
    // The spellings a form-data document, statechart,
    // pipeline document or software-identification tag
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/vnd.adobe.xfdf" to
        "application/vnd.adobe.xfdf",
    "application/xfdf+xml" to
        "application/vnd.adobe.xfdf",
    "application/scxml+xml" to "application/scxml+xml",
    "application/x-scxml+xml" to "application/scxml+xml",
    "application/xproc+xml" to "application/xproc+xml",
    "application/x-xproc+xml" to "application/xproc+xml",
    "application/swid+xml" to "application/swid+xml",
    "application/x-swid+xml" to "application/swid+xml",
    // The spellings a harvest response, catalogue
    // response, access-policy document or service error
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/oai-pmh+xml" to
        "application/oai-pmh+xml",
    "application/x-oai-pmh+xml" to
        "application/oai-pmh+xml",
    "application/vnd.ogc.csw_xml" to
        "application/vnd.ogc.csw_xml",
    "application/csw+xml" to
        "application/vnd.ogc.csw_xml",
    "application/xacml+xml" to "application/xacml+xml",
    "application/x-xacml+xml" to "application/xacml+xml",
    "application/vnd.ogc.ows_xml" to
        "application/vnd.ogc.ows_xml",
    "application/ows+xml" to
        "application/vnd.ogc.ows_xml",
    // The spellings a catalog item, news document,
    // filter document or location-service answer
    // arrives under share the one root element, judged
    // above, so the declared name is kept.
    "application/vnd.iptc.g2.catalogitem+xml" to
        "application/vnd.iptc.g2.catalogitem+xml",
    "application/catalogitem+xml" to
        "application/vnd.iptc.g2.catalogitem+xml",
    "application/newsml+xml" to "application/newsml+xml",
    "application/x-newsml+xml" to "application/newsml+xml",
    "application/vnd.ogc.filter+xml" to
        "application/vnd.ogc.filter+xml",
    "application/filter+xml" to
        "application/vnd.ogc.filter+xml",
    "application/lost+xml" to "application/lost+xml",
    "application/x-lost+xml" to "application/lost+xml",
    // The spellings a key container, problem document,
    // sign-in assertion or load-control document arrives
    // under share the one root element, judged above, so
    // the declared name is kept.
    "application/pskc+xml" to "application/pskc+xml",
    "application/x-pskc+xml" to "application/pskc+xml",
    "application/problem+xml" to
        "application/problem+xml",
    "application/x-problem+xml" to
        "application/problem+xml",
    "application/samlassertion+xml" to
        "application/samlassertion+xml",
    "application/x-samlassertion+xml" to
        "application/samlassertion+xml",
    "application/load-control+xml" to
        "application/load-control+xml",
    "application/x-load-control+xml" to
        "application/load-control+xml",
    // The spellings a sensor list, module document,
    // location answer or configuration error arrives
    // under share the one root element, judged above, so
    // the declared name is kept.
    "application/senml+xml" to "application/senml+xml",
    "application/x-senml+xml" to "application/senml+xml",
    "application/yin+xml" to "application/yin+xml",
    "application/x-yin+xml" to "application/yin+xml",
    "application/held+xml" to "application/held+xml",
    "application/x-held+xml" to "application/held+xml",
    "application/xcap-error+xml" to
        "application/xcap-error+xml",
    "application/x-xcap-error+xml" to
        "application/xcap-error+xml",
    // The spellings a discovery document, signature
    // document, interface description or target
    // description arrives under share the one root
    // element, judged above, so the declared name is
    // kept.
    "application/xrds+xml" to "application/xrds+xml",
    "application/x-xrds+xml" to "application/xrds+xml",
    "application/dsig+xml" to "application/dsig+xml",
    "application/x-dsig+xml" to "application/dsig+xml",
    "application/urc-uisocketdesc+xml" to
        "application/urc-uisocketdesc+xml",
    "application/x-urc-uisocketdesc+xml" to
        "application/urc-uisocketdesc+xml",
    "application/urc-targetdesc+xml" to
        "application/urc-targetdesc+xml",
    "application/x-urc-targetdesc+xml" to
        "application/urc-targetdesc+xml",
    // The spellings a cell model, catalogue record,
    // resource list or optimised package part arrives
    // under share the one root element, judged above, so
    // the declared name is kept.
    "application/cellml+xml" to "application/cellml+xml",
    "application/x-cellml+xml" to
        "application/cellml+xml",
    "application/marcxml+xml" to
        "application/marcxml+xml",
    "application/x-marcxml+xml" to
        "application/marcxml+xml",
    "application/rlmi+xml" to "application/rlmi+xml",
    "application/x-rlmi+xml" to "application/rlmi+xml",
    "application/xop+xml" to "application/xop+xml",
    "application/x-xop+xml" to "application/xop+xml",
    // The spellings a download description, patch
    // error, resource-list change or data patch arrives
    // under share the one root element, judged above, so
    // the declared name is kept. The older download
    // description shares the metalink root with its
    // successor, so it joins that family.
    "application/metalink+xml" to
        "application/metalink4+xml",
    "application/x-metalink+xml" to
        "application/metalink4+xml",
    "application/patch-ops-error+xml" to
        "application/patch-ops-error+xml",
    "application/x-patch-ops-error+xml" to
        "application/patch-ops-error+xml",
    "application/resource-lists-diff+xml" to
        "application/resource-lists-diff+xml",
    "application/x-resource-lists-diff+xml" to
        "application/resource-lists-diff+xml",
    "application/yang-patch+xml" to
        "application/yang-patch+xml",
    "application/x-yang-patch+xml" to
        "application/yang-patch+xml",
    // The spellings an installer script, streaming
    // manifest, download descriptor or
    // device-management document arrives under share
    // the one root element, judged above, so the
    // declared name is kept. The device-management
    // document shares the SyncML root with the sync
    // document, so it joins that family.
    "application/vnd.apple.installer+xml" to
        "application/vnd.apple.installer+xml",
    "application/installer+xml" to
        "application/vnd.apple.installer+xml",
    "application/vnd.ms-sstr+xml" to
        "application/vnd.ms-sstr+xml",
    "application/sstr+xml" to
        "application/vnd.ms-sstr+xml",
    "application/vnd.oma.dd+xml" to
        "application/vnd.oma.dd+xml",
    "application/dd+xml" to
        "application/vnd.oma.dd+xml",
    "application/vnd.syncml.dm+xml" to
        "application/vnd.syncml+xml",
    "application/dm+xml" to
        "application/vnd.syncml+xml",
    // The spellings a launch descriptor, media
    // metafile, layout document or rights initiator
    // arrives under share the one root element, judged
    // above, so the declared name is kept. The audio,
    // video and shortcut metafile spellings are the
    // same ASX document under other names.
    "application/x-java-jnlp-file" to
        "application/x-java-jnlp-file",
    "application/x-java-jnlp" to
        "application/x-java-jnlp-file",
    "video/x-ms-asx" to "video/x-ms-asx",
    "audio/x-ms-wax" to "video/x-ms-asx",
    "video/x-ms-wvx" to "video/x-ms-asx",
    "video/x-ms-wmx" to "video/x-ms-asx",
    "application/vnd.scribus" to
        "application/vnd.scribus",
    "application/x-scribus" to
        "application/vnd.scribus",
    "application/vnd.ms-playready.initiator+xml" to
        "application/vnd.ms-playready.initiator+xml",
    "application/ms-playready.initiator+xml" to
        "application/vnd.ms-playready.initiator+xml",
    // The spellings a score, model-exchange, video-editor
    // or city-model document arrives under share the one
    // root element, judged above, so the declared name is
    // kept. The compressed score spelling is a zip inside
    // and is deliberately not claimed here.
    "application/x-musescore+xml" to
        "application/x-musescore+xml",
    "application/musescore+xml" to
        "application/x-musescore+xml",
    "application/vnd.xmi+xml" to
        "application/vnd.xmi+xml",
    "application/xmi+xml" to
        "application/vnd.xmi+xml",
    "text/x-xmi" to "application/vnd.xmi+xml",
    "application/x-kdenlive" to
        "application/x-kdenlive",
    "application/vnd.kde.kdenlive" to
        "application/x-kdenlive",
    "application/vnd.ogc.citygml+xml" to
        "application/vnd.ogc.citygml+xml",
    "application/citygml+xml" to
        "application/vnd.ogc.citygml+xml",
    // The spellings a music project, circuit design,
    // animation or bank statement arrives under share
    // the one root element, judged above, so the
    // declared name is kept. The compressed project and
    // animation spellings are packed inside and are
    // deliberately not claimed here.
    "application/x-lmms-project" to
        "application/x-lmms-project",
    "application/x-lmms" to "application/x-lmms-project",
    "application/x-eagle" to "application/x-eagle",
    "application/eagle+xml" to "application/x-eagle",
    "application/x-synfig" to "application/x-synfig",
    "application/x-sif" to "application/x-synfig",
    "application/x-ofx" to "application/x-ofx",
    "application/ofx" to "application/x-ofx",
    // The spellings a form, news message, station
    // record or survey model arrives under share the
    // one root element, judged above, so the declared
    // name is kept. A packed form names itself on its
    // first line instead and is sniffed there.
    "application/vnd.xfdl" to "application/vnd.xfdl",
    "application/x-xfdl" to "application/vnd.xfdl",
    "application/vnd.iptc.g2.newsmessage+xml" to
        "application/vnd.iptc.g2.newsmessage+xml",
    "application/newsmessage+xml" to
        "application/vnd.iptc.g2.newsmessage+xml",
    "application/vnd.fdsn.stationxml+xml" to
        "application/vnd.fdsn.stationxml+xml",
    "application/stationxml+xml" to
        "application/vnd.fdsn.stationxml+xml",
    "application/x-landxml" to "application/x-landxml",
    "application/vnd.landxml+xml" to
        "application/x-landxml",
    // The spellings a citation style, diagram, manifest
    // patch or rights object arrives under share the one
    // root element, judged above, so the declared name is
    // kept. The packed diagram spellings are pictures
    // inside and are deliberately not claimed here.
    "application/vnd.citationstyles.style+xml" to
        "application/vnd.citationstyles.style+xml",
    "application/citationstyles.style+xml" to
        "application/vnd.citationstyles.style+xml",
    "application/vnd.jgraph.mxfile" to
        "application/vnd.jgraph.mxfile",
    "application/x-drawio" to
        "application/vnd.jgraph.mxfile",
    "application/dash-patch+xml" to
        "application/dash-patch+xml",
    "application/x-dash-patch+xml" to
        "application/dash-patch+xml",
    "application/vnd.oma.drm.rights+xml" to
        "application/vnd.oma.drm.rights+xml",
    "application/oma.drm.rights+xml" to
        "application/vnd.oma.drm.rights+xml",
    // The spellings a chemistry drawing or trusted list
    // arrives under share the one root element, judged
    // above, so the declared name is kept. A media
    // playlist is a SMIL document and a Quicken or
    // QuickBooks statement is an OFX document, so each
    // joins that family and keeps its declared name; the
    // binary chemistry spelling is packed inside and is
    // deliberately not claimed here.
    "application/vnd.chemdraw+xml" to
        "application/vnd.chemdraw+xml",
    "chemical/x-cdxml" to "application/vnd.chemdraw+xml",
    "application/etsi.tsl+xml" to
        "application/vnd.etsi.tsl+xml",
    "application/vnd.ms-wpl" to "application/smil+xml",
    "application/vnd.intu.qfx" to "application/x-ofx",
    "application/vnd.intu.qbo" to "application/x-ofx",
    // The spellings a bill of materials, wireframe,
    // accounts book or print ticket arrives under share
    // the one root element, judged above, so the declared
    // name is kept. A compressed accounts book is packed
    // inside and is deliberately not claimed here.
    "application/vnd.cyclonedx+xml" to
        "application/vnd.cyclonedx+xml",
    "application/cyclonedx+xml" to
        "application/vnd.cyclonedx+xml",
    "application/vnd.balsamiq.bmml+xml" to
        "application/vnd.balsamiq.bmml+xml",
    "application/bmml+xml" to
        "application/vnd.balsamiq.bmml+xml",
    "application/x-gnucash" to "application/x-gnucash",
    "application/gnucash" to "application/x-gnucash",
    "application/vnd.ms-printing.printticket+xml" to
        "application/vnd.ms-printing.printticket+xml",
    "application/printticket+xml" to
        "application/vnd.ms-printing.printticket+xml",
    // The spellings a landmark collection, device
    // description, client message or server message
    // arrives under share the one root element, judged
    // above, so the declared name is kept. A packed
    // landmark collection or device description is
    // binary inside and is deliberately not claimed
    // here.
    "application/vnd.nokia.landmarkcollection+xml" to
        "application/vnd.nokia.landmarkcollection+xml",
    "application/landmarkcollection+xml" to
        "application/vnd.nokia.landmarkcollection+xml",
    "application/vnd.syncml.dmddf+xml" to
        "application/vnd.syncml.dmddf+xml",
    "application/syncml.dmddf+xml" to
        "application/vnd.syncml.dmddf+xml",
    "application/vnd.wv.csp+xml" to
        "application/vnd.wv.csp+xml",
    "application/vnd.wv.csp.xml" to
        "application/vnd.wv.csp+xml",
    "application/vnd.wv.ssp+xml" to
        "application/vnd.wv.ssp+xml",
    "application/vnd.wv.ssp.xml" to
        "application/vnd.wv.ssp+xml",
    // The spellings a typing notice, key-press request,
    // key-press answer or push-to-talk settings
    // document arrives under share the one root
    // element, judged above, so the declared name is
    // kept.
    "application/im-iscomposing+xml" to
        "application/im-iscomposing+xml",
    "application/iscomposing+xml" to
        "application/im-iscomposing+xml",
    "application/kpml-request+xml" to
        "application/kpml-request+xml",
    "application/x-kpml-request+xml" to
        "application/kpml-request+xml",
    "application/kpml-response+xml" to
        "application/kpml-response+xml",
    "application/x-kpml-response+xml" to
        "application/kpml-response+xml",
    "application/poc-settings+xml" to
        "application/poc-settings+xml",
    "application/x-poc-settings+xml" to
        "application/poc-settings+xml",
    // The spellings an IMS service note, a
    // supplementary-services document, a USSD message
    // or a mid-call note arrives under share the one
    // root element, judged above, so the declared
    // name is kept.
    "application/3gpp-ims+xml" to
        "application/3gpp-ims+xml",
    "application/x-3gpp-ims+xml" to
        "application/3gpp-ims+xml",
    "application/vnd.etsi.simservs+xml" to
        "application/vnd.etsi.simservs+xml",
    "application/simservs+xml" to
        "application/vnd.etsi.simservs+xml",
    "application/vnd.3gpp.ussd+xml" to
        "application/vnd.3gpp.ussd+xml",
    "application/3gpp.ussd+xml" to
        "application/vnd.3gpp.ussd+xml",
    "application/vnd.3gpp.mid-call+xml" to
        "application/vnd.3gpp.mid-call+xml",
    "application/3gpp.mid-call+xml" to
        "application/vnd.3gpp.mid-call+xml",
    // The spellings a mission-critical talk, data or
    // video note, or a location note, arrives under
    // share the one root element, judged above, so
    // the declared name is kept.
    "application/vnd.3gpp.mcptt-info+xml" to
        "application/vnd.3gpp.mcptt-info+xml",
    "application/3gpp.mcptt-info+xml" to
        "application/vnd.3gpp.mcptt-info+xml",
    "application/vnd.3gpp.mcdata-info+xml" to
        "application/vnd.3gpp.mcdata-info+xml",
    "application/3gpp.mcdata-info+xml" to
        "application/vnd.3gpp.mcdata-info+xml",
    "application/vnd.3gpp.mcvideo-info+xml" to
        "application/vnd.3gpp.mcvideo-info+xml",
    "application/3gpp.mcvideo-info+xml" to
        "application/vnd.3gpp.mcvideo-info+xml",
    "application/vnd.3gpp.mcptt-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/3gpp.mcptt-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/vnd.3gpp.mcdata-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/3gpp.mcdata-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/vnd.3gpp.mcvideo-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/3gpp.mcvideo-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    // The spellings a mission-critical talk, data or
    // video broadcast-usage note, or the newer talk
    // broadcast-usage note, arrives under share the one
    // root element, judged above, so the declared name
    // is kept.
    "application/vnd.3gpp.mcptt-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcptt-mbms-usage-info+xml",
    "application/3gpp.mcptt-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcptt-mbms-usage-info+xml",
    "application/vnd.3gpp.mcdata-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcdata-mbms-usage-info+xml",
    "application/3gpp.mcdata-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcdata-mbms-usage-info+xml",
    "application/vnd.3gpp.mcvideo-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcvideo-mbms-usage-info+xml",
    "application/3gpp.mcvideo-mbms-usage-info+xml" to
        "application/vnd.3gpp.mcvideo-mbms-usage-info+xml",
    "application/vnd.3gpp.mcptt-mbs-usage-info+xml" to
        "application/vnd.3gpp.mcptt-mbs-usage-info+xml",
    "application/3gpp.mcptt-mbs-usage-info+xml" to
        "application/vnd.3gpp.mcptt-mbs-usage-info+xml",
    // The spellings the newer video broadcast-usage
    // note, or a SEAL note, arrives under share the one
    // root element, judged above, so the declared name
    // is kept. The SEAL location note shares the
    // location-info root, so it joins that family.
    "application/vnd.3gpp.mcvideo-mbs-usage-info+xml" to
        "application/vnd.3gpp.mcvideo-mbs-usage-info+xml",
    "application/3gpp.mcvideo-mbs-usage-info+xml" to
        "application/vnd.3gpp.mcvideo-mbs-usage-info+xml",
    "application/vnd.3gpp.seal-info+xml" to
        "application/vnd.3gpp.seal-info+xml",
    "application/3gpp.seal-info+xml" to
        "application/vnd.3gpp.seal-info+xml",
    "application/vnd.3gpp.seal-unicast-info+xml" to
        "application/vnd.3gpp.seal-unicast-info+xml",
    "application/3gpp.seal-unicast-info+xml" to
        "application/vnd.3gpp.seal-unicast-info+xml",
    "application/vnd.3gpp.seal-mbms-usage-info+xml" to
        "application/vnd.3gpp.seal-mbms-usage-info+xml",
    "application/3gpp.seal-mbms-usage-info+xml" to
        "application/vnd.3gpp.seal-mbms-usage-info+xml",
    "application/vnd.3gpp.seal-mbs-usage-info+xml" to
        "application/vnd.3gpp.seal-mbs-usage-info+xml",
    "application/3gpp.seal-mbs-usage-info+xml" to
        "application/vnd.3gpp.seal-mbs-usage-info+xml",
    "application/vnd.3gpp.seal-network-qos-management-info+xml" to
        "application/vnd.3gpp.seal-network-qos-management-info+xml",
    "application/3gpp.seal-network-qos-management-info+xml" to
        "application/vnd.3gpp.seal-network-qos-management-info+xml",
    "application/vnd.3gpp.seal-app-comm-requirements-info+xml" to
        "application/vnd.3gpp.seal-app-comm-requirements-info+xml",
    "application/3gpp.seal-app-comm-requirements-info+xml" to
        "application/vnd.3gpp.seal-app-comm-requirements-info+xml",
    "application/vnd.3gpp.seal-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    "application/3gpp.seal-location-info+xml" to
        "application/vnd.3gpp.mcptt-location-info+xml",
    // The spellings a WAP push document, a provisioning
    // document, an email notification or a synced email
    // object arrives under share the one root element,
    // judged above, so the declared name is kept.
    "text/vnd.wap.si" to "text/vnd.wap.si",
    "text/wap.si" to "text/vnd.wap.si",
    "text/vnd.wap.sl" to "text/vnd.wap.sl",
    "text/wap.sl" to "text/vnd.wap.sl",
    "text/vnd.wap.co" to "text/vnd.wap.co",
    "text/wap.co" to "text/vnd.wap.co",
    "text/vnd.wap.connectivity-xml" to
        "text/vnd.wap.connectivity-xml",
    "text/wap.connectivity-xml" to
        "text/vnd.wap.connectivity-xml",
    "text/vnd.wap.emn+xml" to "text/vnd.wap.emn+xml",
    "application/vnd.wap.emn+xml" to
        "text/vnd.wap.emn+xml",
    "text/wap.emn+xml" to "text/vnd.wap.emn+xml",
    "application/vnd.omads-email+xml" to
        "application/vnd.omads-email+xml",
    "application/omads-email+xml" to
        "application/vnd.omads-email+xml",
    // The imaging and clinical spellings share the one
    // root element each, judged above, so the declared
    // name is kept; the encapsulated clinical spelling
    // joins the clinical family.
    "application/dicom+xml" to "application/dicom+xml",
    "application/cda+xml" to "application/cda+xml",
    "application/xml+cda" to "application/cda+xml",
    // The privacy-policy, search-description and
    // document-directory spellings share the one root
    // element each, judged above, so the declared name
    // is kept.
    "application/auth-policy+xml" to
        "application/auth-policy+xml",
    "application/x-auth-policy+xml" to
        "application/auth-policy+xml",
    "application/common-policy+xml" to
        "application/auth-policy+xml",
    "application/opensearchdescription+xml" to
        "application/opensearchdescription+xml",
    "application/x-opensearchdescription+xml" to
        "application/opensearchdescription+xml",
    "application/vnd.oma.xcap-directory+xml" to
        "application/vnd.oma.xcap-directory+xml",
    "application/oma.xcap-directory+xml" to
        "application/vnd.oma.xcap-directory+xml",
    "application/directory+xml" to
        "application/vnd.oma.xcap-directory+xml",
)

/**
 * The whole [signature] at the start of [prefix], naming the
 * kind; -1 in it matches any byte. A body too short to hold
 * the signature whole names nothing here.
 */
private fun signatureMatches(
    prefix: ByteArray,
    length: Int,
    signature: List<Int>,
): Boolean =
    length >= signature.size &&
        signatureStartMatches(prefix, signature.size, signature)

/** The first [length] bytes of [signature], for a short body. */
private fun signatureStartMatches(
    prefix: ByteArray,
    length: Int,
    signature: List<Int>,
): Boolean {
    for (i in 0 until length) {
        val expected = signature[i]
        if (expected >= 0 && (prefix[i].toInt() and 0xFF) != expected) {
            return false
        }
    }
    return true
}

private fun asciiSignature(text: String): List<Int> =
    text.map { it.code }

/** An ftyp box naming [brand]: four size bytes, then the brand. */
private fun ftypSignature(brand: String): List<Int> =
    listOf(-1, -1, -1, -1) + asciiSignature("ftyp") + asciiSignature(brand)

private val IMAGE_SIGNATURES: Map<String, List<List<Int>>> = mapOf(
    "image/png" to listOf(
        listOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
    ),
    "image/jpeg" to listOf(listOf(0xFF, 0xD8, 0xFF)),
    "image/gif" to listOf(
        asciiSignature("GIF87a"),
        asciiSignature("GIF89a"),
    ),
    "image/webp" to listOf(
        asciiSignature("RIFF") + listOf(-1, -1, -1, -1) +
            asciiSignature("WEBP"),
    ),
    "image/bmp" to listOf(asciiSignature("BM")),
    "image/tiff" to listOf(
        listOf(0x49, 0x49, 0x2A, 0x00),
        listOf(0x4D, 0x4D, 0x00, 0x2A),
        listOf(0x49, 0x49, 0x2B, 0x00),
        listOf(0x4D, 0x4D, 0x00, 0x2B),
    ),
    // An icon, or a cursor in the same container with its
    // own kind word: both travel under the icon type, and a
    // claimed one wearing the cursor word was refused under
    // its own honest name.
    "image/x-icon" to listOf(
        listOf(0x00, 0x00, 0x01, 0x00),
        listOf(0x00, 0x00, 0x02, 0x00),
    ),
    "image/avif" to listOf(ftypSignature("avif"), ftypSignature("avis")),
    "image/heic" to listOf(
        ftypSignature("heic"),
        ftypSignature("heix"),
        ftypSignature("hevc"),
        ftypSignature("hevx"),
    ),
    "image/heif" to listOf(
        ftypSignature("mif1"),
        ftypSignature("mif2"),
        ftypSignature("msf1"),
        ftypSignature("heim"),
        ftypSignature("heis"),
    ),
    "image/jxl" to listOf(listOf(0xFF, 0x0A), ftypSignature("jxl ")),
    "image/jp2" to listOf(
        listOf(
            0x00, 0x00, 0x00, 0x0C, 0x6A, 0x50, 0x20, 0x20,
            0x0D, 0x0A, 0x87, 0x0A,
        ),
        ftypSignature("jp2 "), ftypSignature("jpx "),
        ftypSignature("jpm "),
    ),
    // A Photoshop document opens with its signature and
    // version word; a DWG drawing opens with its release
    // code, AC10 and two digits for every release since
    // R10 (a later code in that shape is a newer drawing,
    // not an error), or one of the older dotted codes.
    "image/vnd.adobe.photoshop" to listOf(asciiSignature("8BPS")),
    // A DjVu book or scan: the form opening, its size, and
    // the kind word -- a single page, a bundled document or
    // an included one.
    "image/vnd.djvu" to listOf(
        asciiSignature("AT&TFORM") + listOf(-1, -1, -1, -1) +
            asciiSignature("DJVU"),
        asciiSignature("AT&TFORM") + listOf(-1, -1, -1, -1) +
            asciiSignature("DJVM"),
        asciiSignature("AT&TFORM") + listOf(-1, -1, -1, -1) +
            asciiSignature("DJVI"),
    ),
    // A telescope image, named with a picture type: its
    // first header card whole, as with the plain spelling.
    "image/fits" to listOf(
        asciiSignature("SIMPLE  =" + " ".repeat(19) + "T"),
    ),
    "image/vnd.dwg" to (0..99).map {
        asciiSignature("AC10" + it.toString().padStart(2, '0'))
    } + listOf(
        asciiSignature("AC1.2"), asciiSignature("AC1.3"),
        asciiSignature("AC1.4"), asciiSignature("AC2.10"),
        asciiSignature("AC2.21"), asciiSignature("AC2.22"),
    ),
    // The remaining picture kinds name themselves too, and
    // a claimed one whose bytes name none of these is an
    // error answer, not a picture to hand a viewer that
    // would fail on it far from the download. The newer
    // still kinds and the texture kinds open with their own
    // names whole, the animated and Mac icon kinds with
    // theirs, and the layered and film kinds likewise; a
    // Radiance picture and a pixmap name themselves in
    // their first line, and a Netpbm picture by its kind
    // letter, digit and the blank that must follow. The
    // older workstation kinds are judged by the fields
    // that tell them from chance bytes: a PCX version,
    // encoding and depth in range, an SGI storage and depth
    // in range, a DDS header of its one size. A picture
    // kind with no opening of its own stays unjudged under
    // its own type rather than guessed at: a Targa file
    // names itself only in a footer at its end, and a
    // bitmap in C source opens with a define line any
    // header can wear.
    "image/qoi" to listOf(asciiSignature("qoif")),
    "image/x-exr" to listOf(listOf(0x76, 0x2F, 0x31, 0x01)),
    "image/vnd.ms-dds" to listOf(
        asciiSignature("DDS ") + listOf(0x7C, 0x00, 0x00, 0x00),
    ),
    "image/ktx" to listOf(
        listOf(
            0xAB, 0x4B, 0x54, 0x58, 0x20, 0x31,
            0x31, 0xBB, 0x0D, 0x0A, 0x1A, 0x0A,
        ),
    ),
    "image/ktx2" to listOf(
        listOf(
            0xAB, 0x4B, 0x54, 0x58, 0x20, 0x32,
            0x30, 0xBB, 0x0D, 0x0A, 0x1A, 0x0A,
        ),
    ),
    "image/x-icns" to listOf(asciiSignature("icns")),
    "image/x-mng" to listOf(
        listOf(0x8A) + asciiSignature("MNG") +
            listOf(0x0D, 0x0A, 0x1A, 0x0A),
    ),
    "image/x-jng" to listOf(
        listOf(0x8B) + asciiSignature("JNG") +
            listOf(0x0D, 0x0A, 0x1A, 0x0A),
    ),
    "image/flif" to listOf(asciiSignature("FLIF")),
    "image/bpg" to listOf(listOf(0x42, 0x50, 0x47, 0xFB)),
    // The JPEG XR opening shares its first two bytes with
    // a little-endian TIFF and parts from it at the third.
    "image/vnd.ms-photo" to listOf(listOf(0x49, 0x49, 0xBC)),
    "image/vnd.radiance" to listOf(
        asciiSignature("#?RADIANCE\n"),
        asciiSignature("#?RGBE\n"),
    ),
    "image/x-xpixmap" to listOf(asciiSignature("/* XPM */")),
    "image/x-xcf" to listOf(asciiSignature("gimp xcf ")),
    "image/x-dpx" to listOf(
        asciiSignature("SDPX"),
        asciiSignature("XPDS"),
    ),
    "image/x-cineon" to listOf(listOf(0x80, 0x2A, 0x5F, 0xD7)),
    "image/vnd.zbrush.pcx" to listOf(0, 2, 3, 4, 5).flatMap { version ->
        listOf(1, 2, 4, 8).map { depth ->
            listOf(0x0A, version, 0x01, depth)
        }
    },
    "image/x-sgi" to listOf(0, 1).flatMap { storage ->
        listOf(1, 2).map { depth -> listOf(0x01, 0xDA, storage, depth) }
    },
    "image/x-sun-raster" to listOf(listOf(0x59, 0xA6, 0x6A, 0x95)),
    "image/x-portable-bitmap" to netpbmSignatures("P1", "P4"),
    "image/x-portable-graymap" to netpbmSignatures("P2", "P5"),
    "image/x-portable-pixmap" to netpbmSignatures("P3", "P6"),
    "image/x-portable-anymap" to netpbmSignatures("P7"),
)

/** A Netpbm kind word and the blank that must follow it. */
private fun netpbmSignatures(vararg kinds: String): List<List<Int>> =
    kinds.flatMap { kind ->
        listOf('\n', '\r', ' ', '\t').map { asciiSignature(kind + it) }
    }

/** Declared spellings of a kind whose signature is known above. */
private val IMAGE_MIME_ALIASES = mapOf(
    "image/jpg" to "image/jpeg",
    "image/pjpeg" to "image/jpeg",
    "image/x-png" to "image/png",
    "image/x-ms-bmp" to "image/bmp",
    "image/vnd.microsoft.icon" to "image/x-icon",
    "image/jpx" to "image/jp2",
    "image/jpm" to "image/jp2",
    "image/exr" to "image/x-exr",
    "image/x-openexr" to "image/x-exr",
    "image/x-dds" to "image/vnd.ms-dds",
    "image/x-ktx" to "image/ktx",
    "image/x-ktx2" to "image/ktx2",
    "image/icns" to "image/x-icns",
    "image/mng" to "image/x-mng",
    "image/jng" to "image/x-jng",
    "image/x-flif" to "image/flif",
    "image/x-bpg" to "image/bpg",
    "image/jxr" to "image/vnd.ms-photo",
    "image/x-hdr" to "image/vnd.radiance",
    "image/hdr" to "image/vnd.radiance",
    "image/x-pcx" to "image/vnd.zbrush.pcx",
    "image/sgi" to "image/x-sgi",
    "image/x-rgb" to "image/x-sgi",
    "image/x-cmu-raster" to "image/x-sun-raster",
    "image/dpx" to "image/x-dpx",
    "image/vnd.smpte.dpx" to "image/x-dpx",
    "image/cineon" to "image/x-cineon",
    "image/x-pbm" to "image/x-portable-bitmap",
    "image/x-pgm" to "image/x-portable-graymap",
    "image/x-ppm" to "image/x-portable-pixmap",
    "image/x-pam" to "image/x-portable-anymap",
    "image/x-dxf" to "image/vnd.dxf",
)

/**
 * Whether the first bytes open as an SVG picture: its own tag
 * at the start, past a byte-order mark and blank space, or
 * after an XML declaration, a comment or an SVG doctype. A web
 * page carrying an inline SVG opens as a page, not a picture,
 * and is not claimed here.
 */
private fun looksLikeSvg(prefix: ByteArray, length: Int): Boolean {
    var start = 0
    if (length >= 3 &&
        prefix[0] == 0xEF.toByte() && prefix[1] == 0xBB.toByte() &&
        prefix[2] == 0xBF.toByte()
    ) {
        start = 3
    }
    while (start < length && prefix[start].isPageBlank()) start++
    if (matchesTag(prefix, start, length, "<svg")) return true
    if (matchesAscii(prefix, start, length, "<?xml") ||
        matchesAscii(prefix, start, length, "<!--") ||
        matchesTag(prefix, start, length, "<!doctype svg")
    ) {
        return (start until length).any {
            matchesTag(prefix, it, length, "<svg")
        }
    }
    return false
}

// A kilobyte, so a PDF header sitting past leading junk
// (readers accept it within the first kilobyte) is seen.
private const val BODY_PREFIX_BYTES = 1024

/**
 * The declared body length, or null when it cannot be trusted as
 * the length of what [decodedBodyStream] will produce. Content-
 * Length counts the encoded bytes, so beside a content encoding
 * it would make every honest download look truncated (or, past
 * the size cap, refuse one that would have decoded small); the
 * callers' counting and caps still guard the decoded stream.
 */
internal fun HttpURLConnection.declaredBodyLength(): Long? {
    if (contentEncodingTokens().isNotEmpty()) return null
    return getHeaderField("Content-Length")
        ?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
}

/**
 * The server's own checksum for the body, checked while it is
 * copied, or a check that always passes when none was named.
 *
 * Length alone cannot catch a body that arrived the right size
 * but with wrong bytes in it — a proxy or storage host serving a
 * stale or damaged copy of exactly the declared length passes
 * every counting check and is saved as the real download or
 * picture. A server that names a digest has said what the bytes
 * must hash to, so they are held to it: Repr-Digest covers the
 * representation data this app saves, and Content-Digest covers
 * the content as sent, which is the same bytes only when no
 * content encoding wraps them (beside gzip it would hash the
 * encoded stream, so it is not read there). Only sha-256 and
 * sha-512 count; a weaker or malformed value names no check,
 * as a junk Retry-After names no wait, instead of failing a
 * download over a header this app cannot use. Contradictory
 * values for one algorithm are kept both, so they fail: at
 * most one of them can be the body that arrived.
 */
internal class BodyDigestCheck private constructor(
    private val checks: List<Pair<MessageDigest, ByteArray>>,
) {
    private var verdict: Boolean? = null

    /** Whether the server named a usable digest at all. */
    val named: Boolean get() = checks.isNotEmpty()

    fun update(buffer: ByteArray, offset: Int, length: Int) {
        for ((digest, _) in checks) digest.update(buffer, offset, length)
    }

    /** True when every named digest matches the bytes fed in. */
    fun matches(): Boolean {
        verdict?.let { return it }
        val result = checks.all { (digest, expected) ->
            MessageDigest.isEqual(digest.digest(), expected)
        }
        verdict = result
        return result
    }

    companion object {
        internal fun of(connection: HttpURLConnection): BodyDigestCheck {
            val named = ArrayList<Pair<String, ByteArray>>()
            named += parseDigestHeaders(connection.headerValues("Repr-Digest"))
            if (connection.contentEncodingTokens().isEmpty()) {
                named += parseDigestHeaders(connection.headerValues("Content-Digest"))
            }
            val checks = named
                .distinctBy { (algorithm, expected) ->
                    algorithm + ":" + expected.joinToString(",")
                }
                .map { (algorithm, expected) ->
                    MessageDigest.getInstance(algorithm) to expected
                }
            return BodyDigestCheck(checks)
        }
    }
}

/** Every value of [name], however the server capitalised it. */
private fun HttpURLConnection.headerValues(name: String): List<String> =
    runCatching {
        headerFields.entries
            .filter { it.key != null && it.key.equals(name, ignoreCase = true) }
            .flatMap { it.value.orEmpty() }
    }.getOrDefault(emptyList())

/**
 * Usable digests from structured-field dictionary values such as
 * sha-256=:base64:, sha-512=:base64: — parameters after a
 * semicolon are not part of the value. Anything else (another
 * algorithm, a value not wrapped in colons, base64 that does
 * not decode to that algorithm's length) is passed over.
 */
internal fun parseDigestHeaders(values: List<String>): List<Pair<String, ByteArray>> {
    val found = ArrayList<Pair<String, ByteArray>>()
    for (value in values) {
        if (value.length > MAX_DIGEST_HEADER_CHARS) continue
        for (entry in value.split(',')) {
            if (found.size >= MAX_DIGEST_ENTRIES) return found
            val pair = entry.substringBefore(';')
            val equals = pair.indexOf('=')
            if (equals < 0) continue
            val (algorithm, length) = when (
                pair.substring(0, equals).trim().lowercase(Locale.ROOT)
            ) {
                "sha-256" -> "SHA-256" to 32
                "sha-512" -> "SHA-512" to 64
                else -> continue
            }
            val encoded = pair.substring(equals + 1).trim()
            if (encoded.length < 2 || !encoded.startsWith(":") ||
                !encoded.endsWith(":")
            ) {
                continue
            }
            val decoded = runCatching {
                Base64.decode(encoded.substring(1, encoded.length - 1), Base64.DEFAULT)
            }.getOrNull() ?: continue
            if (decoded.size == length) found += algorithm to decoded
        }
    }
    return found
}

private const val MAX_DIGEST_HEADER_CHARS = 4096
private const val MAX_DIGEST_ENTRIES = 8

/**
 * How long a refused fetch should wait before trying again, in
 * the coarsest unit that does not understate it, or null when
 * the server named no wait.
 *
 * A 429 or 503 that carries Retry-After is the server saying
 * exactly when a retry stands a chance; reporting only the
 * status code leaves the person pressing again at once, which
 * earns the same refusal and can lengthen the limit. GitHub
 * answers a spent rate limit with 403 or 429 and an
 * X-RateLimit-Reset epoch instead, so that header is read for
 * those two codes when Retry-After is absent. Any other code
 * keeps the plain failure wording: a wait beside a 404 would
 * promise a retry that cannot help.
 */
internal class RetryWait(val quantity: Int, val pluralsRes: Int, val english: String)

internal fun HttpURLConnection.retryWait(nowMillis: Long = System.currentTimeMillis()): RetryWait? {
    val code = responseCode
    val seconds = when (code) {
        429, 503 -> parseRetryAfterSeconds(getHeaderField("Retry-After"), nowMillis)
            ?: if (code == 429) {
                parseRateLimitResetSeconds(getHeaderField("X-RateLimit-Reset"), nowMillis)
            } else {
                null
            }
        403 -> parseRateLimitResetSeconds(getHeaderField("X-RateLimit-Reset"), nowMillis)
        else -> null
    } ?: return null
    return retryWaitForSeconds(seconds)
}

/**
 * Seconds named by a Retry-After header: a plain count, or an
 * HTTP-date the wait runs until. Zero, a past date, and
 * anything unparseable name no wait at all, so the caller
 * keeps its plain wording instead of inventing one.
 */
internal fun parseRetryAfterSeconds(header: String?, nowMillis: Long): Long? {
    val value = header?.trim().orEmpty()
    if (value.isEmpty()) return null
    if (value.all { it.isDigit() }) {
        // A count past nine digits is not a wait anyone can
        // act on, and reading it risks overflow for nothing.
        if (value.length > MAX_RETRY_DIGITS) return null
        return value.toLongOrNull()?.takeIf { it > 0 }
    }
    for (pattern in HTTP_DATE_PATTERNS) {
        val parsed = try {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
                isLenient = false
            }.parse(value)
        } catch (t: Throwable) {
            null
        } ?: continue
        val waitMillis = parsed.time - nowMillis
        if (waitMillis <= 0) return null
        return (waitMillis + 999) / 1000
    }
    return null
}

/** Seconds until an X-RateLimit-Reset epoch, or null if none is ahead. */
internal fun parseRateLimitResetSeconds(header: String?, nowMillis: Long): Long? {
    val value = header?.trim().orEmpty()
    // An epoch in seconds is ten digits for centuries yet;
    // past that the header is not a reset time anyone sent.
    if (value.isEmpty() || value.length > MAX_RESET_DIGITS ||
        !value.all { it.isDigit() }
    ) {
        return null
    }
    val resetMillis = (value.toLongOrNull() ?: return null) * 1000
    val waitMillis = resetMillis - nowMillis
    if (waitMillis <= 0) return null
    return (waitMillis + 999) / 1000
}

/** [seconds] rounded up to whole minutes, hours or days past a minute. */
internal fun retryWaitForSeconds(seconds: Long): RetryWait = when {
    seconds < 60 -> RetryWait(
        seconds.toInt(), R.plurals.retry_wait_seconds,
        if (seconds == 1L) "1 second" else "$seconds seconds",
    )
    seconds < 3600 -> {
        val minutes = ((seconds + 59) / 60).toInt()
        RetryWait(
            minutes, R.plurals.retry_wait_minutes,
            if (minutes == 1) "1 minute" else "$minutes minutes",
        )
    }
    seconds < 86_400 -> {
        val hours = ((seconds + 3599) / 3600).toInt()
        RetryWait(
            hours, R.plurals.retry_wait_hours,
            if (hours == 1) "1 hour" else "$hours hours",
        )
    }
    else -> {
        val days = ((seconds + 86_399) / 86_400).toInt()
        RetryWait(
            days, R.plurals.retry_wait_days,
            if (days == 1) "1 day" else "$days days",
        )
    }
}

/** Bare encoding tokens from the header, identity (no encoding) dropped. */
private fun HttpURLConnection.contentEncodingTokens(): List<String> =
    getHeaderField("Content-Encoding")
        ?.split(',')
        ?.map { it.trim().lowercase(Locale.ROOT) }
        ?.filter { it.isNotEmpty() && it != "identity" }
        .orEmpty()

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_RETRY_DIGITS = 9
private const val MAX_RESET_DIGITS = 10
private val HTTP_DATE_PATTERNS = listOf(
    "EEE, dd MMM yyyy HH:mm:ss zzz",
    "EEEE, dd-MMM-yy HH:mm:ss zzz",
    "EEE MMM d HH:mm:ss yyyy",
)
private const val MAX_ENCODING_LAYERS = 3
private const val MAX_ENCODING_NAME_CHARS = 64
private const val MAX_REDIRECTS = 5
private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 60_000
