package com.sleepysoong.logent.websearch

import java.net.URL
import java.net.URLDecoder
import java.nio.CharBuffer
import java.util.Base64

/** 검색 결과 한 건이에요. [url]은 리다이렉트 래퍼를 벗긴 실제 주소예요. */
internal data class SearchHit(val title: String, val url: String, val snippet: String)

/**
 * 의존성 없는 검색 결과 HTML/Markdown 파서예요.
 *
 * 코어 `HtmlText`의 공급자별 파서와 같은 제목·URL·요약 규칙을 옮겼어요.
 * 파싱 입력은 512KiB로 제한하고, 정규식은 한 번씩만 훑어요.
 */
internal object SearchHtml {
    private const val MAX_PARSE_CHARS = 512 * 1024
    private const val MAX_URL_CHARS = 2_048
    private const val MAX_INITIAL_CAPACITY = 32

    private val ICA = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

    private val TAG = Regex("<[^>]*>")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+([.,!?;:)\\]])")
    private val HREF_ATTR = Regex("href\\s*=\\s*([\"'])(.*?)\\1", ICA)

    private val TITLE_LINK = Regex(
        "<a\\b[^>]*class=[\"'][^\"']*result__a[^\"']*[\"'][^>]*>(.*?)</a\\s*>",
        ICA,
    )
    private val SNIPPET = Regex(
        "<(a|div|span|td)\\b[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</\\1\\s*>",
        ICA,
    )
    private val MD_LINK = Regex("^\\s*\\d+\\.\\s*\\[(.*?)\\]\\((.*?)\\)\\s*$")
    private val MD_ESCAPE = Regex("\\\\([\\\\`*_{}\\[\\]()#+.!>-])")
    private val MD_HEADING = Regex("^\\s*#+\\s*")
    private val BING_BLOCK = Regex("<li class=\"b_algo\".*?</li>", ICA)
    private val BING_LINK = Regex("<h2[^>]*>.*?<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", ICA)
    private val BING_SNIPPET = Regex("<p[^>]*>(.*?)</p>", ICA)

    private val ENTITY = Regex("&(#(?:[xX][0-9A-Fa-f]{1,6}|\\d{1,7})|[A-Za-z][A-Za-z0-9]{1,31});")
    private val ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to "\u00A0", "copy" to "\u00A9", "reg" to "\u00AE", "trade" to "\u2122",
        "hellip" to "\u2026", "mdash" to "\u2014", "ndash" to "\u2013",
        "lsquo" to "\u2018", "rsquo" to "\u2019", "ldquo" to "\u201C", "rdquo" to "\u201D",
        "laquo" to "\u00AB", "raquo" to "\u00BB", "middot" to "\u00B7", "bull" to "\u2022",
        "deg" to "\u00B0", "plusmn" to "\u00B1", "times" to "\u00D7", "divide" to "\u00F7",
        "frac12" to "\u00BD", "frac14" to "\u00BC", "frac34" to "\u00BE",
        "sup2" to "\u00B2", "sup3" to "\u00B3", "micro" to "\u00B5",
        "para" to "\u00B6", "sect" to "\u00A7", "cent" to "\u00A2",
        "pound" to "\u00A3", "yen" to "\u00A5", "euro" to "\u20AC",
        "larr" to "\u2190", "rarr" to "\u2192", "harr" to "\u2194",
        "ge" to "\u2265", "le" to "\u2264", "ne" to "\u2260", "infin" to "\u221E",
    )

    /** `&amp;`, `&#65;`, `&#x1F600;` 같은 참조를 실제 문자로 바꿔요. 모르는 이름은 그대로 둬요. */
    fun decodeEntities(value: String): String {
        if (value.indexOf('&') < 0) return value
        return ENTITY.replace(value) { match ->
            val body = match.groups[1]?.value ?: return@replace match.value
            if (body[0] == '#') {
                numericEntity(body) ?: match.value
            } else {
                ENTITIES[body] ?: ENTITIES[body.lowercase()] ?: match.value
            }
        }
    }

    /** DuckDuckGo HTML 결과 페이지에서 제목/실제 URL/스니펫을 뽑아요. */
    fun parseDuckDuckGo(html: String, limit: Int): List<SearchHit> {
        if (html.isEmpty() || limit <= 0) return emptyList()
        val source = cap(html)
        val iterator = TITLE_LINK.findAll(source).iterator()
        if (!iterator.hasNext()) return emptyList()

        val initialCap = minOf(limit, MAX_INITIAL_CAPACITY)
        val hits = ArrayList<SearchHit>(initialCap)
        val seen = HashSet<String>(initialCap * 2)
        // 1-lookahead로 순회해 limit에 도달하면 남은 HTML 매칭을 즉시 중단해요.
        var current: MatchResult? = iterator.next()
        while (current != null) {
            val next = if (iterator.hasNext()) iterator.next() else null
            val linkStart = current.range.first
            val linkEnd = current.range.last + 1
            val tagEnd = source.indexOf('>', linkStart)
            val href = if (tagEnd in linkStart until linkEnd) {
                HREF_ATTR.find(CharBuffer.wrap(source, linkStart, tagEnd))?.groups?.get(2)?.value.orEmpty()
            } else {
                ""
            }
            val url = normalizeResultUrl(cleanUrl(href))
            if (url != null && seen.add(url)) {
                val nextStart = next?.range?.first ?: source.length
                val snippet = if (linkEnd < nextStart) {
                    SNIPPET.find(CharBuffer.wrap(source, linkEnd, nextStart))
                        ?.groups?.get(2)?.value
                        ?.let { inlineText(it).take(400) }
                        .orEmpty()
                } else {
                    ""
                }
                val title = inlineText(current.groups[1]?.value.orEmpty()).take(200)
                hits += SearchHit(title, url, snippet)
                if (hits.size >= limit) break
            }
            current = next
        }
        return hits
    }

    /** Jina Reader가 돌려준 DuckDuckGo lite Markdown에서 결과를 뽑아요. */
    fun parseMarkdownResults(markdown: String, limit: Int): List<SearchHit> {
        if (markdown.isEmpty() || limit <= 0) return emptyList()
        val source = cap(markdown)
        val initialCap = minOf(limit, MAX_INITIAL_CAPACITY)
        val hits = ArrayList<SearchHit>(initialCap)
        val seen = HashSet<String>(initialCap * 2)
        var title: String? = null
        var url: String? = null
        val snippet = StringBuilder()

        fun flush(): Boolean {
            val currentTitle = title
            val currentUrl = url
            if (currentTitle != null && currentUrl != null && seen.add(currentUrl)) {
                val cleanSnippet = if (snippet.isNotEmpty()) cleanMarkdown(snippet.toString()).take(400) else ""
                hits += SearchHit(
                    cleanMarkdown(currentTitle).take(200),
                    currentUrl,
                    cleanSnippet,
                )
                if (hits.size >= limit) return true
            }
            return false
        }

        for (line in source.lineSequence()) {
            val match = MD_LINK.find(line)
            if (match != null) {
                if (flush()) return hits
                title = match.groups[1]?.value.orEmpty()
                url = normalizeResultUrl(cleanUrl(match.groups[2]?.value.orEmpty()))
                snippet.setLength(0)
            } else if (title != null && snippet.length < 600 && line.isNotBlank()) {
                if (snippet.isNotEmpty()) snippet.append(' ')
                snippet.append(line.trim())
            }
        }
        flush()
        return hits
    }

    /** Bing HTML 결과 페이지 파서예요. DDG 직접/Jina가 모두 실패했을 때만 써요. */
    fun parseBing(html: String, limit: Int): List<SearchHit> {
        if (html.isEmpty() || limit <= 0) return emptyList()
        val source = cap(html)
        val initialCap = minOf(limit, MAX_INITIAL_CAPACITY)
        val hits = ArrayList<SearchHit>(initialCap)
        val seen = HashSet<String>(initialCap * 2)
        for (block in BING_BLOCK.findAll(source)) {
            val slice = CharBuffer.wrap(source, block.range.first, block.range.last + 1)
            val link = BING_LINK.find(slice) ?: continue
            val rawHref = link.groups[1]?.value.orEmpty()
            val url = normalizeResultUrl(bingUrl(rawHref)) ?: continue
            if (!seen.add(url)) continue
            val snippet = BING_SNIPPET.find(slice)?.groups?.get(1)?.value
                ?.let { inlineText(it).take(400) }
                .orEmpty()
            hits += SearchHit(inlineText(link.groups[2]?.value.orEmpty()).take(200), url, snippet)
            if (hits.size >= limit) break
        }
        return hits
    }

    /**
     * 결과 URL을 검사해요.
     *
     * http/https 스킴과 호스트가 있어야 하며, 공백·제어문자·2,048자 초과는 버려요.
     * 잘못된 URL은 검색 결과에서 제외해 모델이 열 수 없는 주소를 받지 않게 해요.
     */
    fun normalizeResultUrl(raw: String): String? {
        val value = decodeEntities(raw).trim()
        if (value.isEmpty() || value.length > MAX_URL_CHARS) return null
        // http/https가 아닌 스킴은 URL 파싱 예외를 만들지 않고 바로 걸러요.
        if (!value.startsWith("http://", ignoreCase = true) && !value.startsWith("https://", ignoreCase = true)) {
            return null
        }
        for (i in 0 until value.length) {
            val c = value[i]
            if (c.isWhitespace() || c.isISOControl() || isInvalidUrlChar(c)) return null
        }
        val parsed = runCatching { URL(value) }.getOrNull() ?: return null
        if (parsed.host.isNullOrBlank()) return null
        return value
    }

    private fun isInvalidUrlChar(c: Char): Boolean = when (c) {
        '<', '>', '"', '{', '}', '|', '\\', '^', '`' -> true
        else -> false
    }

    private fun inlineText(html: String): String {
        val stripped = if (html.indexOf('<') >= 0) TAG.replace(html, " ") else html
        val collapsed = collapse(decodeEntities(stripped))
        if (collapsed.isEmpty()) return collapsed
        return SPACE_BEFORE_PUNCT.replace(collapsed, "$1")
    }

    private fun collapse(raw: String): String {
        if (raw.isEmpty()) return ""
        val len = raw.length
        var start = 0
        while (start < len && (raw[start].isWhitespace() || isCollapseSpace(raw[start]))) start++
        if (start == len) return ""
        var end = len
        while (end > start && (raw[end - 1].isWhitespace() || isCollapseSpace(raw[end - 1]))) end--

        // 앞뒤 공백 외에 정규화할 연속/특수 공백이 없으면 부분 문자열만 돌려줘요.
        var needsNormalize = false
        var prevSpace = false
        for (i in start until end) {
            val c = raw[i]
            if (isCollapseSpace(c)) {
                if (c != ' ' || prevSpace) {
                    needsNormalize = true
                    break
                }
                prevSpace = true
            } else {
                prevSpace = false
            }
        }
        if (!needsNormalize) {
            return if (start == 0 && end == len) raw else raw.substring(start, end)
        }

        val out = StringBuilder(end - start)
        prevSpace = false
        for (i in start until end) {
            val c = raw[i]
            if (isCollapseSpace(c)) {
                if (!prevSpace) {
                    out.append(' ')
                    prevSpace = true
                }
            } else {
                out.append(c)
                prevSpace = false
            }
        }
        return out.toString()
    }

    private fun isCollapseSpace(c: Char): Boolean = when (c) {
        ' ', '\t', '\n', '\r', '\u000B', '\u000C',
        '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> c in '\u2000'..'\u200A'
    }

    private fun cleanMarkdown(raw: String): String {
        if (raw.isEmpty()) return ""
        var plain = raw
        if (plain.indexOf('\\') >= 0) plain = MD_ESCAPE.replace(plain, "$1")
        if (plain.contains("**")) plain = plain.replace("**", "")
        if (plain.contains("__")) plain = plain.replace("__", "")
        if (plain.indexOf('`') >= 0) plain = plain.replace("`", "")
        if (plain.indexOf('#') >= 0) plain = MD_HEADING.replace(plain, "")
        return collapse(decodeEntities(plain))
    }

    /** Bing의 /ck/a 리다이렉트에 들어 있는 실제 URL을 풀어요. */
    private fun bingUrl(raw: String): String {
        val decoded = decodeEntities(raw).trim()
        if (!decoded.contains("/ck/a")) return decoded
        val queryStart = decoded.indexOf('?')
        if (queryStart < 0 || queryStart + 1 >= decoded.length) return decoded
        var pos = queryStart + 1
        while (pos <= decoded.length) {
            val amp = decoded.indexOf('&', pos)
            val end = if (amp < 0) decoded.length else amp
            if (end - pos > 2 && decoded[pos] == 'u' && decoded[pos + 1] == '=') {
                var value = percentDecode(decoded.substring(pos + 2, end))
                if (value.startsWith("a1")) value = value.substring(2)
                val url = runCatching {
                    val pad = (4 - value.length % 4) % 4
                    val padded = if (pad == 0) value else value + "=".repeat(pad)
                    String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
                }.getOrNull()
                if (url != null && url.startsWith("http")) return url
            }
            if (amp < 0) break
            pos = amp + 1
        }
        return decoded
    }

    /** `//duckduckgo.com/l/?uddg=...` 래퍼를 벗겨 실제 주소로 만들어요. */
    private fun cleanUrl(raw: String): String {
        val decoded = decodeEntities(raw).trim()
        if (decoded.isEmpty() || !decoded.contains("uddg=")) return decoded
        val queryStart = decoded.indexOf('?')
        if (queryStart < 0 || queryStart + 1 >= decoded.length) return decoded
        var pos = queryStart + 1
        while (pos <= decoded.length) {
            val amp = decoded.indexOf('&', pos)
            val end = if (amp < 0) decoded.length else amp
            if (end - pos >= 5 && decoded.regionMatches(pos, "uddg=", 0, 5)) {
                val target = percentDecode(decoded.substring(pos + 5, end))
                return target.ifEmpty { decoded }
            }
            if (amp < 0) break
            pos = amp + 1
        }
        return decoded
    }

    private fun percentDecode(value: String): String {
        if (value.indexOf('%') < 0 && value.indexOf('+') < 0) return value
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (error: IllegalArgumentException) {
            value
        }
    }

    private fun numericEntity(body: String): String? {
        val code = try {
            val c1 = body[1]
            if (c1 == 'x' || c1 == 'X') body.substring(2).toInt(16) else body.substring(1).toInt()
        } catch (error: NumberFormatException) {
            return null
        }
        if (code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) return null
        return if (Character.isBmpCodePoint(code)) {
            code.toChar().toString()
        } else {
            String(Character.toChars(code))
        }
    }

    private fun cap(html: String): String =
        if (html.length > MAX_PARSE_CHARS) html.substring(0, MAX_PARSE_CHARS) else html
}
