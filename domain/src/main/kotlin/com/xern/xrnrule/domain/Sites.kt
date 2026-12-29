package com.xern.xrnrule.domain

/** Website targets (I18): normalizing what a user types or a browser shows, and matching. */
object Sites {

    /**
     * "https://www.YouTube.com/watch?v=x" -> "youtube.com". Returns null for anything that isn't
     * a plausible host — a search query typed into the address bar, a bare word, an empty bar.
     */
    fun normalize(input: String): String? {
        var s = input.trim().lowercase()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        s = s.replaceFirst(SCHEME, "")
        s = s.takeWhile { it != '/' && it != '?' && it != '#' }
        s = s.substringAfterLast('@').substringBefore(':').trimEnd('.')
        s = s.removePrefix("www.")
        if (s.length > 253) return null
        val labels = s.split('.')
        // One word is a search, not a site, except the laptop's own name: a page served on
        // localhost (any port) is a site like 127.0.0.1's.
        if (labels.size < 2) return s.takeIf { it == "localhost" }
        if (labels.any { !validLabel(it) }) return null
        val tld = labels.last()
        // toIntOrNull: a label of digits can be too long for an Int ("1.1.1.99999999999").
        val isIpv4 = labels.size == 4 && labels.all { l -> l.all(Char::isDigit) && (l.toIntOrNull() ?: 256) <= 255 }
        val tldOk = (tld.length >= 2 && tld.all { it in 'a'..'z' }) || tld.startsWith("xn--")
        return if (isIpv4 || tldOk) s else null
    }

    /** Short and old names of a site, by the main one they stand for. Only for showing: each still blocks on its own. */
    private val ALIASES = mapOf(
        "redd.it" to "reddit.com",
        "twitter.com" to "x.com",
        "t.co" to "x.com",
        "fb.com" to "facebook.com",
        "fb.me" to "facebook.com",
        "fb.watch" to "facebook.com",
        "youtu.be" to "youtube.com",
        "instagr.am" to "instagram.com",
    )

    /**
     * [sites] as a block shows them, one per site: a short or old name (`redd.it`) is left out
     * when its main one (`reddit.com`) is there too. Order is kept.
     */
    fun shown(sites: Collection<String>): List<String> {
        val all = sites.toSet()
        return sites.filter { ALIASES[it]?.let { main -> main !in all } ?: true }
    }

    /**
     * I46: a target or a page as this app keeps them: [normalize]'s host, plus the path under it
     * if there is one ("https://www.YouTube.com/Shorts/" -> "youtube.com/shorts"). Null for
     * anything [normalize] refuses.
     */
    fun normalizeTarget(input: String): String? {
        val host = normalize(input) ?: return null
        val rest = input.trim().replaceFirst(SCHEME, "")
        val at = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (at < 0 || rest[at] != '/') return host
        val path = rest.substring(at).takeWhile { it != '?' && it != '#' }.lowercase().trimEnd('/')
        return host + path.take(MAX_PATH)
    }

    /** The host of a target or page ("youtube.com/shorts" -> "youtube.com"). */
    fun hostOf(location: String): String = location.substringBefore('/')

    /** I70: what a block on every site is asked about as, when no one site is: no page is ever at it. */
    const val ALL = "*"

    /** I70: the engine's own pages, on this device, which a block on every site leaves alone. */
    fun alwaysFree(location: String): Boolean = hostOf(location).let { it == "127.0.0.1" || it == "localhost" }

    /**
     * A page as time per site counts it, on every device: its host without the path (I46), and
     * without "www.", "m." or "mobile.", since "m.youtube.com" is youtube.com to a person reading
     * Insights. Only a prefix with a site still after it goes: "m.com" stays.
     */
    fun usageHost(location: String): String {
        val host = hostOf(location.trim().lowercase())
        for (prefix in USAGE_PREFIXES) {
            val rest = host.removePrefix(prefix)
            if (rest != host && '.' in rest) return rest
        }
        return host
    }

    private val USAGE_PREFIXES = listOf("www.", "m.", "mobile.")

    /**
     * `youtube.com` covers `youtube.com` and `m.youtube.com/anything`, but not `notyoutube.com`.
     * I46: `youtube.com/shorts` covers that path and what's under it, on the same hosts.
     */
    fun matches(location: String, target: String): Boolean {
        val host = hostOf(location)
        val targetHost = hostOf(target)
        if (host != targetHost && !host.endsWith(".$targetHost")) return false
        val want = target.drop(targetHost.length)
        if (want.isEmpty()) return true
        val path = location.drop(host.length)
        return path == want || path.startsWith("$want/")
    }

    /**
     * Every target that [matches] [location]: its host and those it is under, each with no path and
     * with each part of its path. To look up in a set, where asking [matches] of every target is slow.
     */
    fun covering(location: String): List<String> {
        val host = hostOf(location)
        val path = location.drop(host.length)
        val hosts = generateSequence(host) { it.substringAfter('.', "").ifEmpty { null } }
        val paths = listOf("") + path.indices.filter { it > 0 && path[it] == '/' }.map { path.take(it) } + listOfNotNull(path.ifEmpty { null })
        return hosts.flatMap { h -> paths.map { h + it } }.toList()
    }

    /** What both [a] and [b] cover, as one target: `m.video.example` and `video.example/shorts` meet in `m.video.example/shorts`. Null for nothing. */
    fun overlap(a: String, b: String): String? {
        val (hostA, hostB) = hostOf(a) to hostOf(b)
        val host = if (matches(hostA, hostB)) hostA else if (matches(hostB, hostA)) hostB else return null
        val (pathA, pathB) = a.drop(hostA.length) to b.drop(hostB.length)
        val path = if (matches(host + pathA, host + pathB)) pathA else if (matches(host + pathB, host + pathA)) pathB else return null
        return host + path
    }

    /** What both [a] and [b] cover, as targets: every [overlap] between them, but those another covers. */
    fun common(a: Set<String>, b: Set<String>): Set<String> {
        val both = a.flatMapTo(mutableSetOf()) { x -> b.mapNotNull { overlap(x, it) } }
        return both.filterTo(mutableSetOf()) { x -> both.none { it != x && matches(x, it) } }
    }

    private const val MAX_PATH = 200

    /**
     * "https://" in front, "view-source:https://" too. Only in front: a "://" further in belongs
     * to the path or the query, and what follows it isn't the page's host. At most eight of them: a
     * browser puts one in front of another once, and tens of thousands in a row, which any program
     * can send, ran out of stack.
     */
    private val SCHEME = Regex("^(?:[a-z][a-z0-9+.-]*:){1,8}//", RegexOption.IGNORE_CASE)

    /**
     * The override phrase as compared (I34): no accents (a Vietnamese keyboard may add them), no
     * punctuation, case and spacing ignored.
     */
    fun normalizePhrase(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace('đ', 'd').replace('Đ', 'D')
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private fun validLabel(label: String): Boolean =
        label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
}
