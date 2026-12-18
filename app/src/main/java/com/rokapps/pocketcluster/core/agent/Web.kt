package com.rokapps.pocketcluster.core.agent

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Web access for the agent. Keyless search engines block scripted clients more often than not,
 * so search goes to whatever the user configured — a SearXNG instance (JSON API) or a Brave
 * Search API key — and falls back to DuckDuckGo's lite page as a best effort.
 */
class Web(private val searxUrl: String = "", private val braveKey: String = "") {

    data class Result(val title: String, val url: String, val snippet: String)

    fun search(query: String, count: Int = 8): String {
        val q = URLEncoder.encode(query, "UTF-8")
        val results = when {
            searxUrl.isNotBlank() -> JSONObject(get("${searxUrl.trimEnd('/')}/search?q=$q&format=json")).optJSONArray("results")
                ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { Result(it.optString("title"), it.optString("url"), it.optString("content")) } }
                ?: emptyList()
            braveKey.isNotBlank() -> JSONObject(get("https://api.search.brave.com/res/v1/web/search?q=$q&count=$count",
                mapOf("X-Subscription-Token" to braveKey, "Accept" to "application/json")))
                .optJSONObject("web")?.optJSONArray("results")
                ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { Result(it.optString("title"), it.optString("url"), stripTags(it.optString("description"))) } }
                ?: emptyList()
            else -> duckDuckGo(get("https://lite.duckduckgo.com/lite/?q=$q"))
        }
        if (results.isEmpty()) return "no results" +
            if (searxUrl.isBlank() && braveKey.isBlank()) " (DuckDuckGo may be blocking automated searches; set a SearXNG URL or Brave API key in Agent setup)" else ""
        return results.take(count).mapIndexed { i, r -> "${i + 1}. ${r.title}\n   ${r.url}\n   ${r.snippet.take(300)}" }.joinToString("\n")
    }

    fun fetch(url: String, maxChars: Int = AgentTools.MAX_RESULT): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "only http(s) URLs" }
        val (type, body) = getTyped(url)
        val text = if ("html" in type || body.trimStart().startsWith("<")) htmlToText(body) else body
        return AgentTools.truncate(text, maxChars.coerceIn(1000, 30000))
    }

    private fun get(url: String, headers: Map<String, String> = emptyMap()) = getTyped(url, headers).second

    private fun getTyped(url: String, headers: Map<String, String> = emptyMap(), hops: Int = 0): Pair<String, String> {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "en")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = c.responseCode
            if (code in 300..399 && hops < 5) {
                val loc = c.getHeaderField("Location") ?: error("redirect without Location")
                return getTyped(URL(URL(url), loc).toString(), headers, hops + 1) // also crosses http↔https
            }
            if (code !in 200..299) error("HTTP $code for $url")
            val type = c.contentType ?: ""
            require(listOf("text", "json", "xml", "javascript").any { it in type } || type.isEmpty()) { "not a text page ($type)" }
            val bytes = c.inputStream.use { input -> // InputStream.readNBytes is API 33+
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (out.size() < 3_000_000) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                out.toByteArray()
            }
            return type to String(bytes, Charsets.UTF_8)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

        private val ddgLink = Regex("""<a[^>]+href="([^"]+)"[^>]*class=['"]result-link['"][^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val ddgSnippet = Regex("""class=['"]result-snippet['"][^>]*>(.*?)</td>""", RegexOption.DOT_MATCHES_ALL)

        fun duckDuckGo(html: String): List<Result> {
            val links = ddgLink.findAll(html).toList()
            val snippets = ddgSnippet.findAll(html).map { decode(stripTags(it.groupValues[1])).trim() }.toList()
            return links.mapIndexed { i, m ->
                var href = decode(m.groupValues[1])
                // Some variants wrap targets in a redirect: //duckduckgo.com/l/?uddg=<encoded>
                Regex("uddg=([^&]+)").find(href)?.let { href = URLDecoder.decode(it.groupValues[1], "UTF-8") }
                Result(decode(stripTags(m.groupValues[2])).trim(), href, snippets.getOrElse(i) { "" })
            }
        }

        private val drop = Regex("""<(script|style|noscript|svg|head|template)\b.*?</\1\s*>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val breaks = Regex("""<(br|/p|/div|/li|/h[1-6]|/tr|/section|/article|/header|/footer|hr)\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val bullet = Regex("""<li\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val tags = Regex("<[^>]+>")

        fun stripTags(s: String) = s.replace(tags, "")

        fun htmlToText(html: String): String {
            val t = html.replace(drop, " ").replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
                .replace(breaks, "\n").replace(bullet, "\n• ").replace(tags, " ")
            return decode(t).lines().map { it.replace(Regex("[ \t\u00a0]+"), " ").trim() }
                .filter { it.isNotEmpty() }.joinToString("\n")
        }

        fun decode(s: String): String = s
            .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value }
            .replace(Regex("&#[xX]([0-9a-fA-F]+);")) { m -> m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value }
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&")
    }
}
