package com.radhe.assistant.tools

import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Web auzaar — khoj aur page padhna.
 *
 * Koi API key nahi chahiye: khoj pehle DuckDuckGo ke saade
 * HTML page se, woh captcha/block de toh Bing se (2026-12-10
 * jaanch: DuckDuckGo kuch IP par anomaly captcha deta hai,
 * Bing usi samay saaf natije de raha tha). Dono fail hon toh
 * imaandar wajah milegi, nakli natija kabhi nahi. Page padhne me sirf
 * http/https, seema-baddh aakar, script/style hata kar
 * saaf text model ko jata hai.
 */
class WebTools {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun get(url: String): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            return response.code to body
        }
    }

    inner class SearchTool : Tool {
        override val name = "web_search"
        override val description =
            "Internet par khojo. Taaza khabar, daam, ya koi bhi jaankari " +
                "chahiye ho toh pehle yahi chalao, phir zaroorat par web_fetch " +
                "se asal page padho."
        override val parametersJson =
            "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"," +
                "\"description\":\"Khoj ke shabd\"}},\"required\":[\"query\"]}"

        override suspend fun run(argsJson: String): String = withContext(Dispatchers.IO) {
            val query = ToolArgs.string(ToolArgs.parse(argsJson), "query").trim()
            if (query.isBlank()) return@withContext "query khaali hai — kya khoju?"
            try {
                val encoded = URLEncoder.encode(query, "UTF-8")
                var results = try {
                    val (code, html) = get("https://html.duckduckgo.com/html/?q=$encoded")
                    if (code in 200..299) parseSearchResults(html) else emptyList()
                } catch (error: CancellationException) {
                    throw error
                } catch (ignored: Throwable) {
                    emptyList()
                }
                if (results.isEmpty()) {
                    val (code, html) = get("https://www.bing.com/search?q=$encoded")
                    if (code !in 200..299) {
                        return@withContext "Khoj fail hui (HTTP $code). Thodi der baad phir koshish karo."
                    }
                    results = parseBingResults(html)
                }
                if (results.isEmpty()) {
                    "Khoj par kuch nahi mila: $query"
                } else {
                    buildString {
                        append("Khoj natije: ").append(query).append('\n')
                        results.take(MAX_RESULTS).forEachIndexed { index, result ->
                            append(index + 1).append(". ").append(result.title).append('\n')
                            append("   ").append(result.url).append('\n')
                            if (result.snippet.isNotBlank()) {
                                append("   ").append(result.snippet).append('\n')
                            }
                        }
                    }.trimEnd()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Khoj fail hui: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    inner class FetchTool : Tool {
        override val name = "web_fetch"
        override val description =
            "Ek web page kholkar uska saaf text padho. Sirf http/https link chalega."
        override val parametersJson =
            "{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"," +
                "\"description\":\"Page ka poora link\"}},\"required\":[\"url\"]}"

        override suspend fun run(argsJson: String): String = withContext(Dispatchers.IO) {
            val url = ToolArgs.string(ToolArgs.parse(argsJson), "url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return@withContext "Sirf http/https link chalega: $url"
            }
            try {
                val (code, html) = get(url)
                if (code !in 200..299) {
                    return@withContext "Page nahi khula (HTTP $code): $url"
                }
                val text = htmlToText(html)
                if (text.isBlank()) {
                    "Page khula par padhne layak text nahi mila: $url"
                } else if (text.length > MAX_FETCH_CHARS) {
                    text.take(MAX_FETCH_CHARS) +
                        "\n... [page lamba hai, pehle $MAX_FETCH_CHARS akshar dikhaye]"
                } else {
                    text
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Page nahi padh paya: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    private data class SearchResult(val title: String, val url: String, val snippet: String)

    private fun parseSearchResults(html: String): List<SearchResult> {
        val results = mutableListOf<SearchResult>()
        val linkPattern = Regex(
            "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val snippetPattern = Regex(
            "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val snippets = snippetPattern.findAll(html)
            .map { cleanInline(it.groupValues[1]) }.toList()
        for ((index, match) in linkPattern.findAll(html).withIndex()) {
            val rawUrl = decodeEntities(match.groupValues[1])
            val url = unwrapDuckUrl(rawUrl)
            val title = cleanInline(match.groupValues[2])
            if (title.isBlank() || url.isBlank()) continue
            results.add(SearchResult(title, url, snippets.getOrElse(index) { "" }))
        }
        return results
    }


    /** Bing natije: <a href><h2>title</h2></a> + b_lineclamp snippet. */
    private fun parseBingResults(html: String): List<SearchResult> {
        val linkPattern = Regex(
            "<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>\\s*<h2[^>]*>(.*?)</h2>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val snippetPattern = Regex(
            "class=\"b_lineclamp\\d\"[^>]*>(.*?)</p>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val snippets = snippetPattern.findAll(html)
            .map { cleanInline(it.groupValues[1]) }.toList()
        val results = mutableListOf<SearchResult>()
        for (match in linkPattern.findAll(html)) {
            val title = cleanInline(match.groupValues[2])
            val url = decodeEntities(match.groupValues[1])
            if (title.isBlank() || url.contains("bing.com")) continue
            results.add(
                SearchResult(title, url, snippets.getOrElse(results.size) { "" })
            )
            if (results.size >= MAX_RESULTS) break
        }
        return results
    }

    /** DuckDuckGo redirect link ke andar se asal link nikalo. */
    private fun unwrapDuckUrl(raw: String): String {
        val marker = "uddg="
        val at = raw.indexOf(marker)
        if (at < 0) return if (raw.startsWith("//")) "https:$raw" else raw
        val encoded = raw.substring(at + marker.length).substringBefore('&')
        return try {
            java.net.URLDecoder.decode(encoded, "UTF-8")
        } catch (ignored: Throwable) {
            raw
        }
    }

    private fun htmlToText(html: String): String {
        var text = html
        text = Regex(
            "<(script|style|noscript|svg|head)[\\s\\S]*?</\\1>",
            RegexOption.IGNORE_CASE
        ).replace(text, " ")
        text = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE).replace(text, "\n")
        text = Regex(
            "</(p|div|li|h[1-6]|tr|section|article)>",
            RegexOption.IGNORE_CASE
        ).replace(text, "\n")
        text = Regex("<[^>]+>").replace(text, " ")
        text = decodeEntities(text)
        return text.lines()
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun cleanInline(html: String): String =
        decodeEntities(Regex("<[^>]+>").replace(html, " "))
            .replace(Regex("\\s+"), " ").trim()

    private fun decodeEntities(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")

    companion object {
        private const val MAX_RESULTS = 8
        private const val MAX_FETCH_CHARS = 20_000
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }
}
