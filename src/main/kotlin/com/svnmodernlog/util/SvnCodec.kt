package com.svnmodernlog.util

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

object SvnCodec {

    private val STRICT_UTF8_DECODER: ThreadLocal<CharsetDecoder> = ThreadLocal.withInitial {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    }

    private val GBK_CHARSET: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()
    private const val HEX_DIGITS = "0123456789ABCDEF"

    /**
     * Decodes RFC 3986 percent-encoded UTF-8 sequences (%XX) WITHOUT converting '+' into spaces
     * (unlike [java.net.URLDecoder], which corrupts filenames like `c++.txt`).
     */
    fun decodePercent(input: String): String {
        if (!input.contains('%')) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val utf8 = ch.toString().toByteArray(StandardCharsets.UTF_8)
            out.write(utf8, 0, utf8.size)
            i++
        }
        return decodeBytes(out.toByteArray(), stripBom = false)
    }

    private fun isUnescapedPathByte(b: Int): Boolean {
        return (b in 'A'.code..'Z'.code) ||
            (b in 'a'.code..'z'.code) ||
            (b in '0'.code..'9'.code) ||
            b == '-'.code || b == '.'.code || b == '_'.code || b == '~'.code ||
            b == '+'.code || b == '@'.code || b == '!'.code || b == '$'.code ||
            b == '&'.code || b == '\''.code || b == '('.code || b == ')'.code ||
            b == '*'.code || b == ','.code || b == ';'.code || b == '='.code ||
            b == ':'.code
    }

    /**
     * Encodes a single unencoded SVN path segment deterministically from UTF-8 bytes per RFC 3986,
     * preserving valid pchars such as `+` and `@` while percent-encoding spaces (`%20`), `%` (`%25`),
     * and all non-ASCII (e.g. CJK) bytes across every OS/locale.
     */
    fun encodePathSegment(segment: String): String {
        if (segment.isEmpty()) return ""
        val utf8 = segment.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(utf8.size * 2)
        for (rawByte in utf8) {
            val b = rawByte.toInt() and 0xFF
            if (isUnescapedPathByte(b)) {
                sb.append(b.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_DIGITS[b ushr 4])
                sb.append(HEX_DIGITS[b and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * Joins an already-encoded SVN repository/branch base URL with an unencoded relative path.
     */
    fun buildEncodedUrl(encodedBaseUrl: String, unencodedRelativePath: String): String {
        val cleanBase = encodedBaseUrl.trimEnd('/')
        val cleanRel = unencodedRelativePath.trim('/')
        if (cleanRel.isEmpty()) return cleanBase
        val encodedRel = cleanRel.split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { encodePathSegment(it) }
        return "$cleanBase/$encodedRel"
    }

    /**
     * Appends an explicit `@pegRevision` or a protective trailing `@` so SVN CLI never misinterprets
     * `@` characters inside filenames (e.g., `icon@2x.png`) as a peg revision specifier.
     */
    fun formatTargetWithPeg(targetUrlOrPath: String, pegRevision: Long? = null): String {
        return if (pegRevision != null && pegRevision > 0L) {
            "$targetUrlOrPath@$pegRevision"
        } else {
            "$targetUrlOrPath@"
        }
    }

    /**
     * Strictly validates UTF-8 bytes first (so valid UTF-8 text legitimately containing U+FFFD
     * is never misdecoded as GBK), falling back to GBK / system default charset only on genuine
     * invalid UTF-8 byte sequences. Optionally strips a leading UTF-8 BOM (`\uFEFF`).
     */
    fun decodeBytes(bytes: ByteArray, stripBom: Boolean = false): String {
        if (bytes.isEmpty()) return ""
        val decoded = try {
            val decoder = STRICT_UTF8_DECODER.get().apply { reset() }
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            val fallbackCharset = GBK_CHARSET ?: Charset.defaultCharset()
            String(bytes, fallbackCharset)
        }
        return if (stripBom && decoded.startsWith('\uFEFF')) {
            decoded.substring(1)
        } else {
            decoded
        }
    }

    /**
     * Returns true ONLY when an SVN CLI error indicates that the requested path/file did not exist
     * at the queried revision (as opposed to network, authentication, or timeout failures).
     */
    fun isSvnPathNotFound(ex: Throwable): Boolean {
        val msg = ex.message.orEmpty()
        return msg.contains("E160013") ||
            msg.contains("W160013") ||
            msg.contains("E195012") ||
            msg.contains("E160006") ||
            msg.contains("path not found", ignoreCase = true) ||
            msg.contains("File not found:", ignoreCase = true) ||
            msg.contains("Unable to find repository location", ignoreCase = true)
    }

    /**
     * Wraps a [CharSequence] with a wall-clock deadline (`System.nanoTime()`), checking the clock
     * every 1,024 character reads so normal multi-line regexes like `.*修复.*` never false-trigger,
     * while genuine exponential backtracking aborts cleanly within the time budget.
     */
    class DeadlineCharSequence(
        private val delegate: CharSequence,
        private val deadlineNanos: Long
    ) : CharSequence {
        private var reads = 0

        override val length: Int
            get() = delegate.length

        override fun get(index: Int): Char {
            if ((++reads and 0x3FF) == 0 && System.nanoTime() > deadlineNanos) {
                throw RegexTimeoutException()
            }
            return delegate[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            return DeadlineCharSequence(delegate.subSequence(startIndex, endIndex), deadlineNanos)
        }

        override fun toString(): String = delegate.toString()
    }

    class RegexTimeoutException : RuntimeException("Regular expression evaluation exceeded time budget")
}
