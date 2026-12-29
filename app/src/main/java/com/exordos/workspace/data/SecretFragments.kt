package com.exordos.workspace.data

import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import java.util.Base64

/** The editor syntax is local. Only authenticated envelopes belong in message Markdown. */
internal object SecretFragments {
    const val MARKER = ":::"
    private const val PREFIX = "urn:secret:"
    private const val LIMIT = 40_000
    private val reference = Regex("""(?:!?\[[^\[\]\r\n]*\]\()?urn:secret:[^\s)]*\)?""", RegexOption.IGNORE_CASE)

    /** Only the authored text of each reply may contain editor syntax. */
    data class Block(val text: String, val quote: String = "")

    data class Draft(val blocks: List<Block>, val attachments: String = "") {
        constructor(text: String) : this(listOf(Block(text)))

        val hasSecrets get() = blocks.any { MARKER in it.text }
        val valid get() = blocks.all { validDraft(it.text) }

        fun markdown(render: (String) -> String = { it }): String =
            blocks.joinToString("\n\n") { it.quote + render(it.text) } + attachments
    }

    data class Ref(val stream: String, val key: String, val envelope: String)
    data class Part(val text: String = "", val secret: Ref? = null)

    fun redact(text: String): String = if (text.contains(PREFIX, true)) reference.replace(text, "[🔒]") else text

    fun parts(text: String): List<Part> = buildList {
        var offset = 0
        for (match in reference.findAll(text)) {
            if (offset < match.range.first) add(Part(text.substring(offset, match.range.first)))
            val value = match.value
            val urn = value.substringAfter("](").removeSuffix(")")
            add(Part(secret = parse(urn)))
            offset = match.range.last + 1
        }
        if (offset < text.length) add(Part(text.substring(offset)))
    }

    private fun parse(urn: String): Ref? {
        if (!urn.startsWith("urn:secret:v1:")) return null
        val fields = urn.removePrefix("urn:secret:v1:").split(':', limit = 3)
        if (fields.size != 3) return null
        val (stream, key, encoded) = fields
        if (parseCanonicalUuid(stream) != stream || parseCanonicalUuid(key) != key || encoded.length !in 1..LIMIT) return null
        val bytes = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull() ?: return null
        if (bytes.size <= 48 || Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != encoded) return null
        return Ref(stream, key, Base64.getEncoder().encodeToString(bytes))
    }

    fun validDraft(text: String): Boolean {
        var from = 0
        while (true) {
            val opening = text.indexOf(MARKER, from)
            if (opening < 0) return true
            val start = opening + MARKER.length
            val end = text.indexOf(MARKER, start)
            if (end < 0 || text.substring(start, end).isBlank()) return false
            from = end + MARKER.length
        }
    }

    fun encode(text: String, stream: String, key: String, encrypt: (ByteArray) -> ByteArray): String =
        encode(Draft(text), stream, key, encrypt)

    fun encode(draft: Draft, stream: String, key: String, encrypt: (ByteArray) -> ByteArray): String {
        require(draft.hasSecrets && draft.valid)
        require(parseCanonicalUuid(stream) == stream && parseCanonicalUuid(key) == key)
        val output = draft.markdown { text -> encodeBlock(text, stream, key, encrypt) }
        require(output.codePointCount(0, output.length) <= LIMIT)
        return output
    }

    private fun encodeBlock(text: String, stream: String, key: String, encrypt: (ByteArray) -> ByteArray): String =
        buildString {
            var from = 0
            while (true) {
                val opening = text.indexOf(MARKER, from)
                if (opening < 0) break
                val start = opening + MARKER.length
                val end = text.indexOf(MARKER, start)
                append(text, from, opening)
                val bytes = text.substring(start, end).toByteArray()
                val encoded = try {
                    Base64.getUrlEncoder().withoutPadding().encodeToString(encrypt(bytes))
                } finally { bytes.fill(0) }
                append("[Секрет](urn:secret:v1:$stream:$key:$encoded)")
                from = end + MARKER.length
            }
            append(text, from, text.length)
        }
}
