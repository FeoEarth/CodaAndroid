// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** SDK BytesLike conversions and bounded, isolated binary operations. */
internal object CodaCodec {
    private const val LIMIT = 12 * 1024 * 1024

    fun bytes(value: Any): ByteArray = when (value) {
        is String -> value.toByteArray()
        is JSONObject -> if (value.has("base64")) base64(value.getString("base64")) else hex(value.getString("hex"))
        is JSONArray -> ByteArray(value.length()) { value.getInt(it).toByte() }
        else -> throw IllegalArgumentException("Expected bytes")
    }.also { require(it.size <= LIMIT) }

    private fun base64(text: String) = Base64.getDecoder().decode(
        text.filterNot(Char::isWhitespace).replace('-', '+').replace('_', '/')
    )

    fun hex(text: String): ByteArray {
        require(text.length % 2 == 0)
        return ByteArray(text.length / 2) { i ->
            (text[i * 2].digitToInt(16) * 16 + text[i * 2 + 1].digitToInt(16)).toByte()
        }
    }

    fun call(method: String, args: JSONArray): Any? {
        fun input() = bytes(args.get(0))
        fun text() = args.getString(0)
        return when (method) {
            "utf8.encode" -> text().toByteArray()
            "latin1.encode" -> {
                val value = text()
                val out = ByteArray(value.codePointCount(0, value.length))
                var i = 0
                for (index in out.indices) {
                    val code = value.codePointAt(i)
                    i += Character.charCount(code)
                    out[index] = code.toByte()
                }
                out
            }
            "text.decode" -> input().toString(when (args.optString(1).lowercase()) {
                "latin1", "iso-8859-1", "binary" -> Charsets.ISO_8859_1
                "gbk", "gb18030", "gb2312" -> charset("GB18030")
                "utf-16le" -> Charsets.UTF_16LE
                "utf-16be" -> Charsets.UTF_16BE
                else -> Charsets.UTF_8
            })
            "atob" -> Base64.getDecoder().decode(text().filterNot(Char::isWhitespace)).toString(Charsets.ISO_8859_1)
            "btoa" -> {
                require(text().all { it.code < 256 })
                Base64.getEncoder().encodeToString(text().toByteArray(Charsets.ISO_8859_1))
            }
            "base64.encode" -> (if (args.optBoolean(1)) Base64.getUrlEncoder().withoutPadding() else Base64.getEncoder())
                .encodeToString(input())
            "base64.decode" -> base64(text())
            "hex.decode" -> hex(text())
            "hex.encode" -> Hex.lower(input())
            "bytes.concat" -> {
                val list = args.getJSONArray(0)
                val out = ByteArrayOutputStream()
                for (i in 0 until list.length()) {
                    val data = bytes(list.get(i))
                    require(out.size() + data.size <= LIMIT)
                    out.write(data)
                }
                out.toByteArray()
            }
            "zlib.inflate" -> inflate(input(), args.optString(1).lowercase())
            "zlib.deflate" -> deflate(input(), args.optString(1).lowercase())
            "multipart" -> multipart(args.getJSONArray(0))
            "url.parse" -> parseUrl(text(), if (args.isNull(1)) null else args.getString(1))
            "decrypt.schemes" -> JSONObject("""{"audio":["qmc","qishui"],"lyrics":["qrc","krc","lrcx"]}""")
            "decrypt.lyrics" -> when (text()) {
                "qrc" -> QQMusicQrc.decryptPlugin(args.getString(1))
                "krc" -> KugouLyrics.decrypt(args.getString(1))
                else -> throw IllegalArgumentException("Unsupported lyric scheme")
            }
            "decrypt.lrcxFactors" -> TimedLyricFormats.factors(text())
            "decrypt.lrcxTiming" -> TimedLyricFormats.timing(args.getLong(0), args.getLong(1), args.getInt(2))
                ?.let { (start, duration) -> JSONObject().put("start", start).put("duration", duration) } ?: JSONObject.NULL
            else -> CodaCrypto.call(method, args)
        }
    }

    private fun deflate(input: ByteArray, format: String): ByteArray {
        val result = ByteArrayOutputStream()
        if (format == "gzip") GZIPOutputStream(result).use { it.write(input) }
        else {
            val codec = Deflater(Deflater.DEFAULT_COMPRESSION, format == "raw" || format == "deflate")
            try {
                DeflaterOutputStream(result, codec).use { it.write(input) }
            } finally { codec.end() }
        }
        return result.toByteArray()
    }

    private fun inflate(input: ByteArray, format: String): ByteArray {
        val gzip = format == "gzip" || (format == "auto" && input.size >= 2 &&
            input[0] == 0x1f.toByte() && input[1] == 0x8b.toByte())
        val codec = if (gzip) null else Inflater(format == "raw" || format == "deflate")
        try {
            val stream = if (codec == null) GZIPInputStream(input.inputStream()) else InflaterInputStream(input.inputStream(), codec)
            return stream.use {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = it.read(buffer)
                    if (read < 0) break
                    require(read > 0 && output.size() + read <= LIMIT)
                    output.write(buffer, 0, read)
                }
                require(codec == null || codec.finished())
                output.toByteArray()
            }
        } finally { codec?.end() }
    }

    private fun multipart(fields: JSONArray): JSONObject {
        val boundary = "----CodaBoundary" + UUID.randomUUID().toString().replace("-", "")
        val output = ByteArrayOutputStream()
        fun header(text: String): String {
            require(text.none { it == '\r' || it == '\n' || it == '\u0000' })
            return text.replace("\"", "%22")
        }
        for (i in 0 until fields.length()) {
            val field = fields.getJSONObject(i)
            val block = buildString {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"").append(header(field.getString("name"))).append('"')
                if (!field.isNull("filename")) append("; filename=\"").append(header(field.getString("filename"))).append('"')
                if (!field.isNull("contentType")) append("\r\nContent-Type: ").append(header(field.getString("contentType")))
                append("\r\n\r\n")
            }
            output.write(block.toByteArray())
            output.write(bytes(field.get("value")))
            output.write("\r\n".toByteArray())
            require(output.size() <= LIMIT)
        }
        output.write("--$boundary--\r\n".toByteArray())
        return JSONObject().put("body", Base64.getEncoder().encodeToString(output.toByteArray()))
            .put("contentType", "multipart/form-data; boundary=$boundary")
    }

    private fun parseUrl(text: String, base: String?): Any = try {
        fun uri(value: String) = URI(value.replace(" ", "%20"))
        val absolute = if (base == null) uri(text) else if (text.startsWith("?")) {
            uri(base.substringBefore('#').substringBefore('?') + text)
        } else uri(base).resolve(uri(text))
        val url = URI(absolute.toASCIIString())
        require(url.isAbsolute)
        val user = url.rawUserInfo.orEmpty()
        JSONObject().put("protocol", url.scheme.lowercase() + ":").put("username", user.substringBefore(':'))
            .put("password", user.substringAfter(':', "")).put("hostname", url.host?.lowercase().orEmpty())
            .put("port", url.port.takeIf { it >= 0 }?.toString().orEmpty())
            .put("pathname", url.rawPath.orEmpty().ifEmpty { if (url.host == null) "" else "/" })
            .put("search", url.rawQuery?.let { "?$it" }.orEmpty())
            .put("hash", url.rawFragment?.let { "#$it" }.orEmpty())
    } catch (_: Exception) { JSONObject.NULL }
}
