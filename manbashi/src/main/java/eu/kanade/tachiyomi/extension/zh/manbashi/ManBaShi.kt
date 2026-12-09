package eu.kanade.tachiyomi.extension.zh.manbashi

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.ParsedHttpSource
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * 漫巴士 (manbashi.com)
 *
 * Next.js App Router（Turbopack）站点。列表项、详情、章节、正文图片全部内嵌在
 * SSR 的 self.__next_f.push([1,"..."]) 载荷里，DOM 里没有对应的漫画节点，
 * 因此列表解析走载荷而不是 jsoup 选择器。
 *
 * 正文图片地址 = {baseUrl}/images/{basePath}/{pages[].f}
 * 图片无扩展名，直接返回 webp。
 */
class ManBaShi : ParsedHttpSource() {

    override val name = "漫巴士"
    override val baseUrl = "https://manbashi.com"
    override val lang = "zh"
    override val supportsLatest = true

    override val client: OkHttpClient = network.cloudflareClient

    private fun headers() = okhttp3.Headers.Builder()
        .add("User-Agent", UA)
        .add("Referer", baseUrl)
        .build()

    override fun popularMangaRequest(page: Int): Request =
        GET("$baseUrl/categories?page=$page&sort=updatedAt:desc", headers())

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/categories?page=$page&sort=updatedAt:desc", headers())

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.isBlank()) return popularMangaRequest(page)
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        return GET("$baseUrl/search?q=$q&page=$page", headers())
    }

    override fun popularMangaParse(response: Response): MangasPage = listParse(response)
    override fun latestUpdatesParse(response: Response): MangasPage = listParse(response)
    override fun searchMangaParse(response: Response): MangasPage = listParse(response)

    private fun listParse(response: Response): MangasPage {
        val payload = nextPayload(response.asJsoup())
        val mangas = ArrayList<SManga>()
        for (m in ITEM_REGEX.findAll(payload)) {
            val url = m.groupValues[1]
            val title = m.groupValues[3]
            if (url.isBlank() || title.isBlank()) continue
            mangas.add(
                SManga.create().apply {
                    setUrlWithoutDomain(url)
                    this.title = unescape(title)
                    thumbnail_url = m.groupValues[2]
                },
            )
        }
        return MangasPage(mangas, mangas.isNotEmpty())
    }

    override fun popularMangaSelector() = throw UnsupportedOperationException()
    override fun latestUpdatesSelector() = throw UnsupportedOperationException()
    override fun searchMangaSelector() = throw UnsupportedOperationException()

    override fun popularMangaNextPageSelector(): String? = null
    override fun latestUpdatesNextPageSelector(): String? = null
    override fun searchMangaNextPageSelector(): String? = null

    override fun popularMangaFromElement(element: Element) = throw UnsupportedOperationException()
    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()
    override fun searchMangaFromElement(element: Element) = throw UnsupportedOperationException()

    override fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        val ld = ldJson(document)
        title = ld?.optString("name")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text().orEmpty()
        description = ld?.optString("description")
        thumbnail_url = ld?.optString("image")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("img[alt=bg]")?.attr("abs:src")
        author = ld?.optJSONArray("author")?.let { arr ->
            (0 until arr.length())
                .mapNotNull { arr.optJSONObject(it)?.optString("name") }
                .filter { it.isNotBlank() }
                .joinToString(", ")
                .ifBlank { null }
        }
        genre = document.select("a[href*=/categories?category=]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
            .ifBlank { null }
        status = SManga.UNKNOWN
    }

    private fun ldJson(document: Document): JSONObject? =
        document.select("script[type=application/ld+json]")
            .mapNotNull { runCatching { JSONObject(it.data()) }.getOrNull() }
            .firstOrNull { it.optString("@type").contains("Comic") }

    override fun chapterListParse(response: Response): List<SChapter> {
        val doc = response.asJsoup()
        val seen = HashSet<String>()
        val out = ArrayList<SChapter>()

        for (a in doc.select("a[href*=/chapter/]")) {
            val href = a.attr("href")
            val name = a.text().trim()
            if (href.isBlank() || name == "开始阅读" || !seen.add(href)) continue
            out.add(
                SChapter.create().apply {
                    setUrlWithoutDomain(href)
                    this.name = name
                },
            )
        }
        return out
    }

    override fun chapterListSelector() = throw UnsupportedOperationException()
    override fun chapterFromElement(element: Element) = throw UnsupportedOperationException()

    override fun pageListParse(document: Document): List<Page> {
        val payload = nextPayload(document)
        val pagesArr = findJsonArray(payload, "pages")
            ?: throw Exception("未找到图片数据，站点可能已改版")
        val basePath = findJsonString(payload, "basePath")
            ?: throw Exception("未找到 basePath")
        val host = (findJsonString(payload, "baseUrl") ?: DEFAULT_IMG_HOST).trimEnd('/')
        val path = basePath.trim('/')

        val out = ArrayList<Page>(pagesArr.length())
        for (i in 0 until pagesArr.length()) {
            val f = pagesArr.optJSONObject(i)?.optString("f")?.takeIf { it.isNotBlank() }
                ?: pagesArr.optString(i)
            if (f.isBlank()) continue
            out.add(Page(i, "", "$host/images/$path/$f"))
        }
        return out
    }

    override fun imageUrlParse(document: Document) = throw UnsupportedOperationException()

    private fun nextPayload(document: Document): String {
        val sb = StringBuilder()
        for (s in document.select("script")) {
            val data = s.data()
            if (!data.contains("__next_f")) continue
            for (m in PUSH_REGEX.findAll(data)) {
                sb.append(unescape(m.groupValues[1]))
            }
        }
        return sb.toString()
    }

    private fun unescape(s: String): String = s
        .replace("\\\\", "\u0001")
        .replace("\\\"", "\"")
        .replace("\\/", "/")
        .replace("\\n", "\n")
        .replace("\u0001", "\\")

    private fun findJsonString(payload: String, key: String): String? =
        Regex("\"$key\":\"([^\"]+)\"").find(payload)?.groupValues?.get(1)

    private fun findJsonArray(payload: String, key: String): JSONArray? {
        val at = payload.indexOf("\"$key\":[")
        if (at < 0) return null
        val start = payload.indexOf('[', at)
        var depth = 0
        var inStr = false
        var esc = false
        var i = start
        while (i < payload.length) {
            val c = payload[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching { JSONArray(payload.substring(start, i + 1)) }.getOrNull()
                        }
                    }
                }
            }
            i++
        }
        return null
    }

    override fun getFilterList() = FilterList()

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        private const val DEFAULT_IMG_HOST = "https://img1.mbs0.top"

        private val PUSH_REGEX = Regex("""__next_f\.push\(\[1,"([\s\S]*?)"\]\)""")

        private val ITEM_REGEX = Regex(
            """\{"href":"(/comic/MBS\d+)","scroll":true.*?"src":"(https://t\.mbs0\.top/[^"]+)","alt":"([^"]*)"""",
        )
    }
}
