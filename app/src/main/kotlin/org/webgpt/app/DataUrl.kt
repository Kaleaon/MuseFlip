package org.webgpt.app

import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * The decoded payload would pass the caller's size ceiling. Its own
 * type so callers can say "too large" instead of a generic failure.
 */
internal class DataUrlTooLargeException :
    IllegalArgumentException("data URL payload too large")

/**
 * Decodes a whole data URL to its bytes, refusing anything that
 * decodes past [maxBytes].
 *
 * Two payload shapes reach here. The bridge and FileReader always
 * send base64 ("data:image/png;base64,..."), but a page download or
 * an inline image may carry plain or percent-encoded data instead
 * ("data:text/plain,Hello%20world", an SVG written out as text).
 * Feeding that second shape to the base64 decoder either throws on
 * the percent signs or, worse, quietly turns plain words made of
 * base64 letters into unrelated bytes and saves those as the file.
 * So the header decides: a base64 token means base64, anything else
 * is read as the bytes the page wrote.
 *
 * Plain reading follows the browser: a percent escape is one byte,
 * a plus sign is a plus sign (not the space of a form encoding),
 * a percent sign that starts no escape stays a percent sign, and
 * an unescaped non-ASCII character is written as UTF-8. Percent
 * bytes pass through untouched, so a declared charset keeps its
 * exact bytes.
 *
 * The ceiling is checked before base64 decoding (by encoded length,
 * so an over-long payload is refused instead of decoded into
 * memory first) and while plain data is read out, byte by byte.
 */
internal fun decodeDataUrl(dataUrl: String, maxBytes: Long): ByteArray {
    var start = 0
    while (start < dataUrl.length && dataUrl[start].isWhitespace()) start++
    require(dataUrl.startsWith("data:", start, ignoreCase = true)) {
        "not a data URL"
    }
    val comma = dataUrl.indexOf(',', start)
    require(comma >= 0) { "data URL has no payload" }
    // The header is a type, maybe a charset, maybe the base64 token:
    // short by construction. A comma far away means the page sent
    // something else, and copying that span to inspect it would
    // duplicate a payload-sized string for nothing.
    require(comma - start <= MAX_HEADER_CHARS) { "data URL header too long" }
    val header = dataUrl.substring(start + "data:".length, comma)
    val payloadStart = comma + 1
    val encodedLength = dataUrl.length - payloadStart

    val isBase64 = header.split(';').any { it.trim().equals("base64", ignoreCase = true) }
    if (isBase64) {
        // Base64 grows the payload by about a third, so an encoded
        // length past that ratio of the ceiling cannot fit under it.
        if (encodedLength.toLong() / 4 * 3 > maxBytes) throw DataUrlTooLargeException()
        val bytes = Base64.decode(dataUrl.substring(payloadStart), Base64.DEFAULT)
        if (bytes.size > maxBytes) throw DataUrlTooLargeException()
        return bytes
    }

    // Plain data shrinks at most three-to-one (every byte written
    // as a percent escape), so a payload longer than three times
    // the ceiling cannot fit under it either.
    if (encodedLength.toLong() > maxBytes * 3 + 3) throw DataUrlTooLargeException()
    val out = ByteArrayOutputStream(minOf(encodedLength, INITIAL_BUFFER_BYTES))
    var index = payloadStart
    while (index < dataUrl.length) {
        val ch = dataUrl[index]
        val escaped = if (ch == '%' && index + 2 < dataUrl.length) {
            val high = hexValue(dataUrl[index + 1])
            val low = hexValue(dataUrl[index + 2])
            if (high >= 0 && low >= 0) high * 16 + low else -1
        } else {
            -1
        }
        when {
            escaped >= 0 -> {
                out.write(escaped)
                index += 3
            }
            ch.code < 128 -> {
                out.write(ch.code)
                index++
            }
            else -> {
                val codePoint = Character.codePointAt(dataUrl, index)
                writeUtf8(out, codePoint)
                index += Character.charCount(codePoint)
            }
        }
        if (out.size() > maxBytes) throw DataUrlTooLargeException()
    }
    return out.toByteArray()
}

private fun hexValue(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

/** Writes one code point as UTF-8; a lone surrogate becomes the replacement character. */
private fun writeUtf8(out: ByteArrayOutputStream, codePoint: Int) {
    val cp = if (codePoint in 0xD800..0xDFFF) 0xFFFD else codePoint
    when {
        cp < 0x80 -> out.write(cp)
        cp < 0x800 -> {
            out.write(0xC0 or (cp shr 6))
            out.write(0x80 or (cp and 0x3F))
        }
        cp < 0x10000 -> {
            out.write(0xE0 or (cp shr 12))
            out.write(0x80 or ((cp shr 6) and 0x3F))
            out.write(0x80 or (cp and 0x3F))
        }
        else -> {
            out.write(0xF0 or (cp shr 18))
            out.write(0x80 or ((cp shr 12) and 0x3F))
            out.write(0x80 or ((cp shr 6) and 0x3F))
            out.write(0x80 or (cp and 0x3F))
        }
    }
}

/** Type, charset and the base64 token fit well inside this. */
private const val MAX_HEADER_CHARS = 1024

/** First allocation for plain data; the stream grows past it as needed. */
private const val INITIAL_BUFFER_BYTES = 64 * 1024
