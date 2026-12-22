package eu.kanade.tachiyomi.extension.zh.hanimeone

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File

class Hanime1 : HttpSource(), ConfigurableSource {
    override val name = "Hanime1.me"
    override val baseUrl = "https://hanimeone.me"
    override val lang = "zh"
    override val supportsLatest = true

    companion object {
        private const val DOMAIN_KEY = "hanime_domain"

        @Volatile
        private var prefsRef: SharedPreferences? = null

        private val stateDir: File by lazy {
            val home = System.getProperty("user.home")
            val tmp = System.getProperty("java.io.tmpdir")
            listOfNotNull(home, tmp)
                .map { File(it) }
                .firstOrNull { it.exists() && it.canWrite() }
                ?: File(".")
        }

        private fun domainFile() = File(stateDir, "hanime_domain.txt")

        private fun readDomainFile(): String =
            runCatching { domainFile().takeIf { it.exists() }?.readText().orEmpty() }
                .getOrDefault("")

        private fun writeDomainFile(value: String) {
            runCatching { domainFile().writeText(value) }
        }
    }

    private fun appContext(): android.content.Context? {
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? android.content.Context
            if (app != null) return app
        }
        runCatching {
            val app = Class.forName("android.app.AppGlobals")
                .getMethod("getInitialApplication")
                .invoke(null) as? android.content.Context
            if (app != null) return app
        }
        runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            val thread = cls.getMethod("currentActivityThread").invoke(null)
            val app = thread?.javaClass?.getMethod("getApplication")?.invoke(thread) as? android.content.Context
            if (app != null) return app
        }
        return null
    }

    private fun prefs(): SharedPreferences? {
        var p = prefsRef
        if (p == null) {
            p = appContext()?.let { PreferenceManager.getDefaultSharedPreferences(it) }
            prefsRef = p
        }
        return p
    }

    private fun siteUrl(): String {
        val stored = runCatching { prefs()?.getString(DOMAIN_KEY, null) }.getOrNull()?.trim().orEmpty()
        val raw = stored.ifEmpty { readDomainFile().trim() }
        if (raw.isBlank()) return baseUrl
        val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
        return url.trimEnd('/')
    }

    private fun absoluteUrl(url: String): String =
        if (url.startsWith("http://") || url.startsWith("https://")) {
            url
        } else {
            siteUrl() + (if (url.startsWith("/")) url else "/$url")
        }

    private fun requestHeaders(): Headers = headersBuilder()
        .set("Referer", "${siteUrl()}/")
        .set("Origin", siteUrl())
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        .set("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
        .set("sec-ch-ua", "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\"")
        .set("sec-ch-ua-mobile", "?0")
        .set("sec-ch-ua-platform", "\"Windows\"")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-User", "?1")
        .set("Upgrade-Insecure-Requests", "1")
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context
        val prefs = runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
        }.getOrNull()
        prefsRef = prefs
        runCatching {
            EditTextPreference(context).apply {
                key = DOMAIN_KEY
                title = "站点域名"
                summary = "默认 https://hanimeone.me（漫画站）；需代理。若遇 Cloudflare 验证，在源页面点右上角地球图标完成验证后再刷新"
                setDefaultValue(baseUrl)
                setOnPreferenceChangeListener { _, newValue ->
                    val value = (newValue as String).trim()
                    prefs?.edit()?.putString(DOMAIN_KEY, value)?.apply()
                    writeDomainFile(value)
                    true
                }
            }.let(screen::addPreference)
        }
    }

    // ======================== 热门 ========================

    override fun popularMangaRequest(page: Int): Request =
        GET("${siteUrl()}/comics", requestHeaders())

    override fun popularMangaParse(response: Response): MangasPage {
        val document = Jsoup.parse(response.body!!.string())
        val mangas = document.select("h3:containsOwn(發燒漫畫) ~ div.comic-rows-videos-div")
            .map { comicDivToManga(it) }
        return MangasPage(mangas, false)
    }

    // ======================== 最新 ========================

    override fun latestUpdatesRequest(page: Int): Request =
        GET("${siteUrl()}/comics?page=$page", requestHeaders())

    override fun latestUpdatesParse(response: Response): MangasPage {
        val document = Jsoup.parse(response.body!!.string())
        val mangas = document.select("h3:containsOwn(最新上傳) ~ div.comic-rows-videos-div")
            .map { comicDivToManga(it) }
        val hasNextPage = document.select("ul.pagination a[rel=next]").isNotEmpty()
        return MangasPage(mangas, hasNextPage)
    }

    // ======================== 搜索 ========================

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val searchUrl = "${siteUrl()}/comics".toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addQueryParameter("query", query)
            .addQueryParameter("page", "$page")

        filters.filterIsInstance<SortFilter>().firstOrNull()?.selected?.let {
            searchUrl.addQueryParameter("sort", it)
        }
        return GET(searchUrl.build(), requestHeaders())
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val document = Jsoup.parse(response.body!!.string())
        val mangas = document.select("div#comics-search-tag-top-row + div div.comic-rows-videos-div")
            .map { comicDivToManga(it) }
        val hasNextPage = document.select("ul.pagination a[rel=next]").isNotEmpty()
        return MangasPage(mangas, hasNextPage)
    }

    // ======================== 详情 ========================

    override fun mangaDetailsRequest(manga: SManga): Request =
        GET(absoluteUrl(manga.url), requestHeaders())

    override fun mangaDetailsParse(response: Response): SManga {
        val document = Jsoup.parse(response.body!!.string())
        val brief = document.select("h3.title.comics-metadata-top-row").first()?.parent()
        return SManga.create().apply {
            url = response.request.url.encodedPath
            brief?.select(".title.comics-metadata-top-row")?.first()?.text()?.let { title = it }
            thumbnail_url = brief?.parent()?.select("div.col-md-4 img")
                ?.attr("data-srcset")?.extraSrc()
            author = selectInfo("作者：", brief) ?: selectInfo("社團：", brief)
            artist = author
            genre = brief?.select(":containsOwn(分類：)")?.select("div.no-select")
                ?.eachText()?.joinToString(", ")
                ?: selectInfo("分類：", brief)
            initialized = true
        }
    }

    // ======================== 章节 ========================

    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> {
        val requestUrl = response.request.url.toString()
        val document = Jsoup.parse(response.body!!.string())
        val chapterList =
            document.select("h3:containsOwn(相關集數列表) ~ div.comic-rows-videos-div")
                .map { element ->
                    SChapter.create().apply {
                        val comicUrl = element.select("a").attr("abs:href")
                        setUrlWithoutDomain("$comicUrl/1")
                        val title = element.select("div.comic-rows-videos-title").text()
                        if (requestUrl == comicUrl) {
                            name = "當前：$title"
                        } else {
                            name = "關聯：$title"
                        }
                    }
                }
        if (chapterList.isEmpty()) {
            return listOf(
                SChapter.create().apply {
                    setUrlWithoutDomain("$requestUrl/1")
                    name = "單章節"
                },
            )
        }
        return chapterList
    }

    // ======================== 页 ========================

    override fun pageListRequest(chapter: SChapter): Request =
        GET(absoluteUrl(chapter.url), requestHeaders())

    override fun pageListParse(response: Response): List<Page> {
        val document = Jsoup.parse(response.body!!.string())
        val currentImage = document.select("img#current-page-image")
        val dataExtension = currentImage.attr("data-extension")
        val prefixRaw = currentImage.attr("data-prefix")
        val dataPrefix = if (prefixRaw.startsWith("//")) "https:$prefixRaw" else prefixRaw
        val pageSize = document.select(".comic-show-content-nav").attr("data-pages").toIntOrNull() ?: 0

        // 画廊可能混用 jpg/webp，data-extension 只对第一张有效；
        // 从漫画页每个缩略图解析出每一页真实的扩展名。
        val comicUrl = response.request.url.toString().substringBeforeLast("/")
        val extensions = runCatching {
            val comicDoc = Jsoup.parse(
                client.newCall(GET(comicUrl, requestHeaders())).execute().body!!.string(),
            )
            comicDoc.select("a img[data-srcset]").mapNotNull { img ->
                val a = img.parent() ?: return@mapNotNull null
                val href = a.attr("abs:href")
                if (!href.startsWith("$comicUrl/")) return@mapNotNull null
                val number = href.substringAfterLast("/")
                if (number.isEmpty() || !number.all { it.isDigit() }) return@mapNotNull null
                number to img.attr("data-srcset").extraSrc().substringAfterLast(".")
            }.toMap()
        }.getOrDefault(emptyMap())

        return List(pageSize) { index ->
            val number = "${index + 1}"
            Page(index, imageUrl = "$dataPrefix$number.${extensions[number] ?: dataExtension}")
        }
    }

    override fun imageUrlParse(response: Response) = throw UnsupportedOperationException("Not used.")

    override fun imageRequest(page: Page): Request =
        GET(
            page.imageUrl!!,
            headersBuilder().set("Referer", "${siteUrl()}/").build(),
        )

    // ======================== 筛选器 ========================

    override fun getFilterList(): FilterList = FilterList(
        SortFilter(),
    )

    // ======================== 解析辅助 ========================

    private fun selectInfo(key: String, brief: Element?): String? =
        brief?.select(":containsOwn($key)")?.select("div.no-select")?.text()

    private fun comicDivToManga(element: Element) = SManga.create().apply {
        setUrlWithoutDomain(element.select("a").attr("abs:href"))
        title = element.select("div.comic-rows-videos-title").text()
        thumbnail_url = element.select("img").attr("data-srcset").extraSrc()
    }

    private fun String.extraSrc(): String = split(",").first()
}
