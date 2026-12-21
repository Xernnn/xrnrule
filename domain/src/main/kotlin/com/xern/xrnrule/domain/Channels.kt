package com.xern.xrnrule.domain

/**
 * Video channels (I71), keyed as xrntube marks a page: a "UC…" id as it is, an "@handle" in
 * lowercase with anything outside ASCII percent-encoded, as it appears in a channel's address.
 */
object Channels {

    private val ID = Regex("UC[A-Za-z0-9_-]{22}")

    /** Only xrntube marks a page, and only on YouTube: a mark elsewhere is any page's own word. */
    fun onVideoSite(location: String): Boolean = Sites.matches(location, "youtube.com")

    /**
     * "@Some.One", "youtube.com/@Some.One/videos" or ".../channel/UC…" -> its key; null for
     * anything that names no channel.
     */
    fun key(input: String): String? {
        val s = input.trim().substringBefore('?').substringBefore('#')
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        for (part in s.split('/')) {
            if (part.startsWith("@")) return handle(part)
            if (ID.matches(part)) return part
        }
        return null
    }

    private fun handle(part: String): String? {
        val out = StringBuilder("@")
        for (cp in part.substring(1).codePoints()) {
            when {
                cp < 0x80 && (Character.isLetterOrDigit(cp) || cp.toChar() in "_.-%") -> out.append(cp.toChar().lowercaseChar())
                cp < 0x80 -> return null
                else -> String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).forEach { out.append('%').append("%02x".format(it.toInt() and 0xff)) }
            }
        }
        return out.takeIf { it.length > 1 }?.toString()
    }
}
