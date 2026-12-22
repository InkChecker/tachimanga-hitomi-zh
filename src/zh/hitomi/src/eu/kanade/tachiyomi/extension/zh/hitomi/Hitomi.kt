package eu.kanade.tachiyomi.extension.zh.hitomi

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import okio.ByteString.Companion.decodeBase64
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class Hitomi : HttpSource(), ConfigurableSource {

    override val name = "Hitomi.la"
    override val baseUrl = "https://hitomi.la"
    override val lang = "zh"
    override val supportsLatest = true

    private val ltnUrl = "https://ltn.gold-usergeneratedcontent.net"
    private val pageSize = 25

    private val typeParams = arrayOf("", "doujinshi", "manga", "artistcg", "gamecg", "imageset", "anime")

    @Volatile
    private var pendingIds: List<Int>? = null

    @Volatile
    private var pendingHasNext: Boolean? = null

    @Volatile
    private var popularCache: PopularCache? = null

    @Volatile
    private var multiSearchCache: Pair<String, List<Int>>? = null

    @Volatile
    private var galleriesIndexVersion: String? = null

    @Volatile
    private var galleriesIndexFetchedAt = 0L

    @Volatile
    private var lastTitleQuery: String? = null

    @Volatile
    private var lastTitleIds: List<Int>? = null

    @Volatile
    private var lastTitleAt = 0L

    private val scanClient by lazy {
        client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    }

    private val termClient by lazy {
        client.newBuilder()
            .callTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val streamClient by lazy {
        client.newBuilder()
            .callTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val blockClient by lazy {
        client.newBuilder()
            .callTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val termCache = HashMap<String, List<Int>>()

    @Volatile
    private var streamCache: StreamCache? = null

    private class StreamCache(val key: String, val path: String) {
        val ids = ArrayList<Int>()
        var offset = 0L
        var eof = false
    }

    @Volatile
    private var candidateCache: CandidateCache? = null

    private class CandidateCache(val key: String, val path: String) {
        val matched = ArrayList<Int>()
        var offset = 0L
        var eof = false
    }

    private val blockCache = java.util.concurrent.ConcurrentHashMap<Int, SManga>()

    private val pageCountCache = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", baseUrl)
        .add("Origin", baseUrl)

    // ======================== 热门 / 最新 ========================

    override fun popularMangaRequest(page: Int): Request =
        nozomiRequest("popular/year-all.nozomi", page)

    override fun popularMangaParse(response: Response): MangasPage {
        Translations.ensureLoaded(client, headers)
        return nozomiParse(response)
    }

    override fun latestUpdatesRequest(page: Int): Request =
        nozomiRequest("index-all.nozomi", page)

    override fun latestUpdatesParse(response: Response): MangasPage {
        Translations.ensureLoaded(client, headers)
        return nozomiParse(response)
    }

    // ======================== 设置 ========================

    companion object {
        private const val BLOCK_KEY = "blocked_tags"
        private const val BLOCK_ENTRIES_KEY = "blocked_tag_entries"
        private const val BLOCK_ENABLED_KEY = "blocklist_enabled"
        private const val MIN_PAGES_KEY = "min_pages"
        private const val MAX_PAGES_KEY = "max_pages"
        private const val SORT_KEY = "default_sort"
        private const val BLACK_KEY = "blocked_mangas"

        @Volatile
        private var memoryBlockEntries = ""

        @Volatile
        private var memoryBlockEntriesSet = false

        @Volatile
        private var memoryMangaBlacklist = ""

        @Volatile
        private var memoryMangaBlacklistSet = false

        @Volatile
        private var memoryBlockEnabled = true

        @Volatile
        private var memoryBlockEnabledSet = false

        @Volatile
        private var memoryMinPages = 0

        @Volatile
        private var memoryMinPagesSet = false

        @Volatile
        private var memoryMaxPages = 0

        @Volatile
        private var memoryMaxPagesSet = false

        private val recentLock = Any()

        @Volatile
        private var prefsRef: SharedPreferences? = null

        @Volatile
        private var memoryBlocklist = ""

        @Volatile
        private var memoryBlocklistSet = false

        @Volatile
        private var memorySort = 0

        @Volatile
        private var memorySortSet = false

        private val stateDir: File by lazy {
            val home = System.getProperty("user.home")
            val tmp = System.getProperty("java.io.tmpdir")
            listOfNotNull(home, tmp)
                .map { File(it) }
                .firstOrNull { it.exists() && it.canWrite() }
                ?: File(".")
        }

        private fun stateFile(name: String) = File(stateDir, name)

        private fun readState(name: String): String =
            runCatching { stateFile(name).takeIf { it.exists() }?.readText().orEmpty() }
                .getOrDefault("")

        private fun writeState(name: String, value: String) {
            runCatching { stateFile(name).writeText(value) }
        }
    }

    private fun configuredSort(): Int {
        if (memorySortSet) return memorySort.coerceIn(0, 5)
        val stored = appPrefs()?.getString(SORT_KEY, null)?.toIntOrNull()
        if (stored != null) return stored.coerceIn(0, 5)
        val fromFile = readState("hitomi_sort.txt").trim().toIntOrNull() ?: 0
        return fromFile.coerceIn(0, 5)
    }

    private data class MangaBlacklist(val ids: Set<String>, val titles: List<String>)

    private fun workBlacklistRaw(prefs: SharedPreferences?): String = when {
        memoryMangaBlacklistSet -> memoryMangaBlacklist
        else -> {
            val stored = prefs?.getString(BLACK_KEY, null)
            if (!stored.isNullOrBlank()) stored else readState("hitomi_blocked_mangas.txt")
        }
    }

    private fun saveWorkBlacklistRaw(raw: String, prefs: SharedPreferences?) {
        memoryMangaBlacklist = raw
        memoryMangaBlacklistSet = true
        writeState("hitomi_blocked_mangas.txt", raw)
        prefs?.edit()?.putString(BLACK_KEY, raw)?.apply()
    }

    private fun tokenGalleryId(token: String): String = when {
        token.contains("/galleries/") -> token.substringAfter("/galleries/").takeWhile { it.isDigit() }
        token.contains("/reader/") -> token.substringAfter("/reader/").takeWhile { it.isDigit() }
        token.all { it.isDigit() } -> token
        else -> ""
    }

    private fun isWorkIdBlocked(id: String, prefs: SharedPreferences?): Boolean =
        workBlacklistRaw(prefs).split(",", "，", "\n", "\r")
            .any { tokenGalleryId(it.trim()) == id }

    private fun toggleWorkBlock(id: String, block: Boolean, prefs: SharedPreferences?) {
        val tokens = workBlacklistRaw(prefs)
            .split(",", "，", "\n", "\r")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        tokens.removeAll { tokenGalleryId(it) == id }
        if (block) tokens.add(id)
        saveWorkBlacklistRaw(tokens.joinToString(", "), prefs)
    }

    private fun loadRecentWorks(): List<Pair<String, String>> {
        val raw = readState("hitomi_recent_works.txt")
        if (raw.isBlank()) return emptyList()
        return raw.split("\n", "\r").mapNotNull { line ->
            val parts = line.split("\t")
            val id = parts.getOrNull(0)?.trim().orEmpty()
            if (id.isEmpty()) null else id to (parts.getOrNull(1)?.trim().orEmpty())
        }
    }

    private fun recordRecentWork(id: String, title: String) {
        if (id.isBlank()) return
        synchronized(recentLock) {
            val entries = loadRecentWorks().toMutableList()
            entries.removeAll { it.first == id }
            val cleanTitle = title.replace("\t", " ").replace("\n", " ").trim()
            entries.add(0, id to cleanTitle)
            writeState(
                "hitomi_recent_works.txt",
                entries.take(15).joinToString("\n") { "${it.first}\t${it.second}" },
            )
        }
    }

    private fun mangaBlacklistRules(): MangaBlacklist {
        val raw = workBlacklistRaw(appPrefs())
        if (raw.isBlank()) return MangaBlacklist(emptySet(), emptyList())

        val ids = HashSet<String>()
        val titles = ArrayList<String>()
        for (part in raw.split(",", "，", "\n", "\r")) {
            val rule = part.trim()
            if (rule.isEmpty()) continue
            val galleryId = tokenGalleryId(rule)
            if (galleryId.isNotEmpty()) {
                ids.add(galleryId)
            } else {
                titles.add(rule.lowercase(Locale.ROOT))
            }
        }
        return MangaBlacklist(ids, titles)
    }

    private fun isBlockedManga(manga: SManga, rules: MangaBlacklist): Boolean {
        if (rules.ids.isEmpty() && rules.titles.isEmpty()) return false
        val id = manga.url.substringAfterLast('/').filter { it.isDigit() }
        if (id.isNotEmpty() && id in rules.ids) return true
        val title = manga.title.lowercase(Locale.ROOT)
        return rules.titles.any { title.contains(it) }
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

    private fun appPrefs(): SharedPreferences? {
        var prefs = prefsRef
        if (prefs == null) {
            prefs = appContext()?.let { PreferenceManager.getDefaultSharedPreferences(it) }
            prefsRef = prefs
        }
        return prefs
    }

    private fun loadBlockEntries(prefs: SharedPreferences?): LinkedHashMap<String, Boolean> {
        val map = LinkedHashMap<String, Boolean>()
        val raw = when {
            memoryBlockEntriesSet -> memoryBlockEntries
            else -> {
                val stored = prefs?.getString(BLOCK_ENTRIES_KEY, null)
                if (!stored.isNullOrBlank()) stored else readState("hitomi_block_entries.txt")
            }
        }
        if (raw.isNotBlank()) {
            for (line in raw.split("\n", "\r")) {
                val parts = line.split("\t")
                val tag = parts.getOrNull(0)?.trim().orEmpty()
                if (tag.isEmpty()) continue
                map[tag] = parts.getOrNull(1)?.trim() != "0"
            }
        }
        if (map.isEmpty()) {
            val old = prefs?.getString(BLOCK_KEY, null)?.takeIf { it.isNotBlank() }
                ?: readState("hitomi_block.txt")
            for (tag in old.split(",", "，", "\n", "\r")) {
                val t = tag.trim()
                if (t.isNotEmpty()) map[t] = true
            }
        }
        return map
    }

    private fun isBlocklistEnabled(prefs: SharedPreferences?): Boolean {
        if (memoryBlockEnabledSet) return memoryBlockEnabled
        val stored = if (prefs?.contains(BLOCK_ENABLED_KEY) == true) {
            prefs.getBoolean(BLOCK_ENABLED_KEY, true)
        } else {
            null
        }
        if (stored != null) return stored
        val fromFile = readState("hitomi_block_enabled.txt").trim()
        return fromFile != "0" && !fromFile.equals("false", ignoreCase = true)
    }

    private fun setBlocklistEnabled(enabled: Boolean, prefs: SharedPreferences?) {
        memoryBlockEnabled = enabled
        memoryBlockEnabledSet = true
        writeState("hitomi_block_enabled.txt", if (enabled) "1" else "0")
        prefs?.edit()?.putBoolean(BLOCK_ENABLED_KEY, enabled)?.apply()
    }

    private fun readIntSetting(
        key: String,
        file: String,
        memory: Int,
        memorySet: Boolean,
        prefs: SharedPreferences?,
    ): Int {
        if (memorySet) return memory
        val stored = prefs?.getString(key, null)?.trim()?.toIntOrNull()
        if (stored != null) return stored
        return readState(file).trim().toIntOrNull() ?: 0
    }

    private fun pageRange(prefs: SharedPreferences?): Pair<Int, Int> {
        val min = readIntSetting(
            MIN_PAGES_KEY,
            "hitomi_min_pages.txt",
            memoryMinPages,
            memoryMinPagesSet,
            prefs,
        ).coerceAtLeast(0)
        val max = readIntSetting(
            MAX_PAGES_KEY,
            "hitomi_max_pages.txt",
            memoryMaxPages,
            memoryMaxPagesSet,
            prefs,
        ).coerceAtLeast(0)
        return if (max > 0 && min > max) max to min else min to max
    }

    private fun fetchPageCount(id: Int): Int? {
        return try {
            val response = blockClient.newCall(
                GET("$ltnUrl/galleries/$id.js", headersBuilder().build()),
            ).execute()
            if (!response.isSuccessful) return null
            val obj = parseGalleryJs(response.body?.string() ?: return null)
            obj.optJSONArray("files")?.length()
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchPageCounts(ids: List<Int>) {
        val missing = ids.filter { !pageCountCache.containsKey(it) }
        if (missing.isEmpty()) return
        val pool = Executors.newFixedThreadPool(minOf(missing.size, 5).coerceAtLeast(1))
        val tasks = missing.map { id -> Callable { id to fetchPageCount(id) } }
        val futures = pool.invokeAll(tasks, 15, TimeUnit.SECONDS)
        for (future in futures) {
            if (future.isCancelled) continue
            runCatching {
                val (id, count) = future.get()
                if (count != null && count >= 0) pageCountCache[id] = count
            }
        }
        pool.shutdownNow()
    }

    private fun saveBlockEntries(entries: Map<String, Boolean>, prefs: SharedPreferences?) {
        val raw = entries.entries.joinToString("\n") { "${it.key}\t${if (it.value) "1" else "0"}" }
        memoryBlockEntries = raw
        memoryBlockEntriesSet = true
        writeState("hitomi_block_entries.txt", raw)
        prefs?.edit()?.putString(BLOCK_ENTRIES_KEY, raw)?.apply()

        val effective = entries.filterValues { it }.keys.joinToString(", ")
        memoryBlocklist = effective
        memoryBlocklistSet = true
        writeState("hitomi_block.txt", effective)
        prefs?.edit()?.putString(BLOCK_KEY, effective)?.apply()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context
        val prefs = runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
        }.getOrNull()
        prefsRef = prefs

        val rows = HashMap<String, Preference>()

        fun addRow(tag: String, blocked: Boolean) {
            val switch = runCatching {
                SwitchPreferenceCompat(context).apply {
                    title = tag
                    isChecked = blocked
                    setOnPreferenceChangeListener { _, newValue ->
                        val current = loadBlockEntries(prefs)
                        current[tag] = newValue as Boolean
                        saveBlockEntries(current, prefs)
                        true
                    }
                }
            }.getOrNull()

            if (switch != null) {
                rows[tag] = switch
                runCatching { screen.addPreference(switch) }
                return
            }

            // 如果宿主不支持 SwitchPreferenceCompat，退化为可点击的 ✓/✗ 行。
            runCatching {
                val row = EditTextPreference(context).apply {
                    title = if (blocked) "✓ $tag" else "✗ $tag"
                    summary = if (blocked) "已屏蔽，点击取消" else "未屏蔽，点击恢复"
                    setOnPreferenceClickListener {
                        val current = loadBlockEntries(prefs)
                        val next = !(current[tag] ?: blocked)
                        current[tag] = next
                        saveBlockEntries(current, prefs)
                        title = if (next) "✓ $tag" else "✗ $tag"
                        summary = if (next) "已屏蔽，点击取消" else "未屏蔽，点击恢复"
                        true
                    }
                }
                rows[tag] = row
                screen.addPreference(row)
            }
        }

        runCatching {
            val enabled = isBlocklistEnabled(prefs)
            val switch = runCatching {
                SwitchPreferenceCompat(context).apply {
                    this.title = "屏蔽词总开关"
                    summary = "关闭后：标签屏蔽列表和搜索筛选里的屏蔽词全部不生效"
                    isChecked = enabled
                    setOnPreferenceChangeListener { _, newValue ->
                        setBlocklistEnabled(newValue as Boolean, prefs)
                        true
                    }
                }
            }.getOrNull()
            if (switch != null) {
                screen.addPreference(switch)
            } else {
                val row = EditTextPreference(context).apply {
                    this.title = if (enabled) "✓ 屏蔽词总开关（已开启）" else "✗ 屏蔽词总开关（已关闭）"
                    summary = "点击切换总开关"
                    setOnPreferenceClickListener {
                        val next = !isBlocklistEnabled(prefs)
                        setBlocklistEnabled(next, prefs)
                        this.title = if (next) "✓ 屏蔽词总开关（已开启）" else "✗ 屏蔽词总开关（已关闭）"
                        true
                    }
                }
                screen.addPreference(row)
            }
        }

        fun addWorkRow(id: String, title: String) {
            val blocked = isWorkIdBlocked(id, prefs)
            val label = "${title.ifBlank { "未命名" }.take(40)}（ID $id）"
            val switch = runCatching {
                SwitchPreferenceCompat(context).apply {
                    this.title = label
                    summary = "最近浏览：开=拉黑，关=恢复"
                    isChecked = blocked
                    setOnPreferenceChangeListener { _, newValue ->
                        toggleWorkBlock(id, newValue as Boolean, prefs)
                        true
                    }
                }
            }.getOrNull()
            if (switch != null) {
                runCatching { screen.addPreference(switch) }
                return
            }
            runCatching {
                val row = EditTextPreference(context).apply {
                    this.title = if (blocked) "✓ $label" else "✗ $label"
                    summary = "最近浏览：点击切换黑名单"
                    setOnPreferenceClickListener {
                        val next = !isWorkIdBlocked(id, prefs)
                        toggleWorkBlock(id, next, prefs)
                        this.title = if (next) "✓ $label" else "✗ $label"
                        true
                    }
                }
                screen.addPreference(row)
            }
        }

        runCatching {
            EditTextPreference(context).apply {
                key = "add_blocked_tag"
                title = "＋ 添加屏蔽标签"
                summary = "输入标签后点确定，例如 female:yuri"
                setDefaultValue("")
                setOnPreferenceChangeListener { pref, newValue ->
                    val tag = (newValue as String).trim()
                    if (tag.isNotEmpty()) {
                        val current = loadBlockEntries(prefs)
                        current[tag] = true
                        saveBlockEntries(current, prefs)
                        val existing = rows[tag]
                        if (existing is SwitchPreferenceCompat) {
                            existing.isChecked = true
                        } else if (existing != null) {
                            existing.title = "✓ $tag"
                            existing.summary = "已屏蔽，点击取消"
                        } else {
                            addRow(tag, true)
                        }
                        (pref as EditTextPreference).text = ""
                    }
                    true
                }
            }.let(screen::addPreference)
        }

        runCatching {
            for ((tag, blocked) in loadBlockEntries(prefs)) addRow(tag, blocked)
        }

        runCatching {
            for ((id, title) in loadRecentWorks()) addWorkRow(id, title)
        }

        runCatching {
            EditTextPreference(context).apply {
                key = SORT_KEY
                title = "默认排序（0-5）"
                summary = "0 日期添加，1 日期发布，2 今日热门，3 本周热门，4 本月热门，5 本年热门"
                setDefaultValue("0")
                setOnPreferenceChangeListener { _, newValue ->
                    val index = (newValue as String).trim().toIntOrNull()?.coerceIn(0, 5) ?: 0
                    memorySort = index
                    memorySortSet = true
                    writeState("hitomi_sort.txt", index.toString())
                    prefs?.edit()?.putString(SORT_KEY, index.toString())?.apply()
                    true
                }
            }.let(screen::addPreference)
        }

        runCatching {
            EditTextPreference(context).apply {
                key = MIN_PAGES_KEY
                title = "最少页数（0=不限）"
                summary = "只显示页数不少于该值的作品"
                setDefaultValue("0")
                setOnPreferenceChangeListener { _, newValue ->
                    val value = (newValue as String).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                    memoryMinPages = value
                    memoryMinPagesSet = true
                    writeState("hitomi_min_pages.txt", value.toString())
                    prefs?.edit()?.putString(MIN_PAGES_KEY, value.toString())?.apply()
                    true
                }
            }.let(screen::addPreference)
        }

        runCatching {
            EditTextPreference(context).apply {
                key = MAX_PAGES_KEY
                title = "最多页数（0=不限）"
                summary = "只显示页数不超过该值的作品"
                setDefaultValue("0")
                setOnPreferenceChangeListener { _, newValue ->
                    val value = (newValue as String).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                    memoryMaxPages = value
                    memoryMaxPagesSet = true
                    writeState("hitomi_max_pages.txt", value.toString())
                    prefs?.edit()?.putString(MAX_PAGES_KEY, value.toString())?.apply()
                    true
                }
            }.let(screen::addPreference)
        }

        runCatching {
            EditTextPreference(context).apply {
                key = BLACK_KEY
                title = "作品黑名单"
                summary = "填作品 ID、链接或标题关键词，多个用逗号分隔；删掉即可恢复"
                setDefaultValue("")
                setOnPreferenceChangeListener { _, newValue ->
                    saveWorkBlacklistRaw(newValue as String, prefs)
                    true
                }
            }.let(screen::addPreference)
        }
    }

    // ======================== 搜索 ========================

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        pendingIds = null
        pendingHasNext = null

        val langFilter = filters.filterIsInstance<LanguageFilter>().firstOrNull()
        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()
        val typeFilter = filters.filterIsInstance<TypeFilter>().firstOrNull()
        val seriesFilter = filters.filterIsInstance<SeriesFilter>().firstOrNull()
        val artistFilter = filters.filterIsInstance<ArtistFilter>().firstOrNull()
        val characterFilter = filters.filterIsInstance<CharacterFilter>().firstOrNull()

        val lang = when (langFilter?.state ?: 0) {
            1 -> "english"
            2 -> "spanish"
            3 -> "chinese"
            4 -> "japanese"
            else -> "all"
        }

        val sortIndex = sortFilter?.state?.index ?: 0
        val sortPrefix = when (sortIndex) {
            1 -> "date/published/"
            2 -> "popular/today/"
            3 -> "popular/week/"
            4 -> "popular/month/"
            5 -> "popular/year/"
            else -> ""
        }

        val start = (page - 1) * pageSize

        fun idsPage(ids: List<Int>, hasNext: Boolean): Request {
            pendingIds = ids
            pendingHasNext = hasNext
            return GET("$ltnUrl/index-all.nozomi", headersBuilder().add("Range", "bytes=0-3").build())
        }

        if (query.isNotBlank()) {
            if (!Translations.isReady && query.any { it in '一'..'鿿' }) {
                Translations.ensureLoaded(client, headers)
            }

            val normalized = normalizeChips(query)
            val terms = parseTerms(normalized)
            val blockPrefs = appPrefs()
            val blockTerms = if (!isBlocklistEnabled(blockPrefs)) {
                emptyList()
            } else {
                val filterBlock = filters.filterIsInstance<BlockFilter>().firstOrNull()?.state.orEmpty()
                val storedBlock = blockPrefs?.getString(BLOCK_KEY, null)
                val fileBlock = readState("hitomi_block.txt")
                val persistentBlock = when {
                    memoryBlocklistSet -> memoryBlocklist
                    !storedBlock.isNullOrBlank() -> storedBlock
                    fileBlock.isNotBlank() -> fileBlock
                    else -> ""
                }
                val combinedBlock = listOf(persistentBlock, filterBlock)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(",")
                parseBlockTerms(combinedBlock)
            }
            val languageTerm = terms.firstOrNull { it.area == "language" && !it.negative }
            val searchLang = languageTerm?.value ?: lang
            val positives = terms.filter { !it.negative && it !== languageTerm }
            val negatives = terms.filter { it.negative }
                .map { it.copy(negative = false) }
                .filter { it.area != "language" } +
                blockTerms.filter { it.area != "language" }

            if (positives.isEmpty()) {
                if (languageTerm != null) {
                    val path = languagePath(languageTerm.value, sortPrefix)
                    if (!tagExists(path)) return idsPage(emptyList(), false)
                    return nozomiRequest(path, page)
                }
                return idsPage(emptyList(), false)
            }

            if (positives.size > 1 || negatives.isNotEmpty()) {
                if (positives.size == 2 && negatives.isEmpty() &&
                    positives.all { it.area != "title" }
                ) {
                    streamTwoTagSearch(page, positives[0], positives[1], searchLang, sortPrefix)
                        ?.let { return it }
                }
                return complexSearch(page, positives, negatives, searchLang, sortPrefix)
            }

            val term = positives.first()
            if (term.area == "language") {
                val path = languagePath(term.value, sortPrefix)
                if (!tagExists(path)) return idsPage(emptyList(), false)
                return nozomiRequest(path, page)
            }
            if (term.area != "title") {
                val path = tagPath(term, sortPrefix, searchLang)
                if (tagExists(path)) return nozomiRequest(path, page)
                val fallback = tagPath(term, "", searchLang)
                if (tagExists(fallback)) return nozomiRequest(fallback, page)
                return idsPage(emptyList(), false)
            }

            val q = term.value
            val allIds = titleSearch(q)
            if (allIds != null) {
                if (sortIndex in 2..5) {
                    val period = when (sortIndex) {
                        2 -> "today"
                        3 -> "week"
                        4 -> "month"
                        else -> "year"
                    }
                    val titleIds = allIds.toHashSet()
                    val target = minOf(start + pageSize + 1, allIds.size)
                    val deadline = System.currentTimeMillis() + 4_000

                    val popLang = popularLang(searchLang, q)
                    var cache = getPopularCache("popular/$period-$popLang.nozomi")
                    var matches = fillSortedIds(cache, titleIds, target, deadline)
                    var sortedOk = matches.size >= target || cache.eof

                    if (!sortedOk && popLang != "all" && System.currentTimeMillis() < deadline) {
                        val allCache = getPopularCache("popular/$period-all.nozomi")
                        val allMatches = fillSortedIds(allCache, titleIds, target, deadline)
                        if (allMatches.size > matches.size) {
                            cache = allCache
                            matches = allMatches
                        }
                        sortedOk = matches.size >= target || cache.eof
                    }

                    // 扫不动或结果残缺时退回默认排序，别让整个请求超时
                    if (!sortedOk) {
                        return idsPage(
                            allIds.drop(start).take(pageSize),
                            allIds.size > start + pageSize,
                        )
                    }

                    return idsPage(
                        matches.drop(start).take(pageSize),
                        matches.size > start + pageSize || !cache.eof,
                    )
                }
                return idsPage(
                    allIds.drop(start).take(pageSize),
                    allIds.size > start + pageSize,
                )
            }

            // galleriesindex 查不到时，退化为按标签路径搜索
            val rawPath = resolveTagPath(q).removeSuffix("-all.nozomi") + "-$searchLang.nozomi"
            val path = withSort(rawPath, sortPrefix)
            if (!tagExists(path)) return idsPage(emptyList(), false)
            return nozomiRequest(path, page)
        }

        seriesFilter?.state?.takeIf { it.isNotBlank() }?.let {
            val s = encodeSegment(it.trim().lowercase(Locale.ROOT))
            return nozomiRequest("series/$sortPrefix$s-$lang.nozomi", page)
        }
        artistFilter?.state?.takeIf { it.isNotBlank() }?.let {
            val s = encodeSegment(it.trim().lowercase(Locale.ROOT))
            return nozomiRequest("artist/$sortPrefix$s-$lang.nozomi", page)
        }
        characterFilter?.state?.takeIf { it.isNotBlank() }?.let {
            val s = encodeSegment(it.trim().lowercase(Locale.ROOT))
            return nozomiRequest("character/$sortPrefix$s-$lang.nozomi", page)
        }
        typeFilter?.let {
            val type = typeParams.getOrNull(it.state).orEmpty()
            if (type.isNotEmpty()) {
                return nozomiRequest("type/$sortPrefix$type-all.nozomi", page)
            }
        }

        val path = when (sortIndex) {
            1 -> "date/published-$lang.nozomi"
            2 -> "popular/today-$lang.nozomi"
            3 -> "popular/week-$lang.nozomi"
            4 -> "popular/month-$lang.nozomi"
            5 -> "popular/year-$lang.nozomi"
            else -> "index-$lang.nozomi"
        }
        return nozomiRequest(path, page)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val ids = pendingIds
        if (ids != null) {
            val hasNext = pendingHasNext ?: false
            pendingIds = null
            pendingHasNext = null
            return idsToMangasPage(ids, hasNext)
        }
        return nozomiParse(response)
    }

    // ======================== 详情 ========================

    override fun mangaDetailsRequest(manga: SManga): Request {
        val id = manga.url.removePrefix("/galleries/")
        return GET("$ltnUrl/galleryblock/$id.html", headersBuilder().build())
    }

    override fun mangaDetailsParse(response: Response): SManga {
        Translations.ensureLoaded(client, headers)
        val doc = Jsoup.parse(response.body!!.string())
        val href = doc.selectFirst("h1.lillie a")?.attr("href") ?: ""
        val id = href.substringAfterLast('-').removeSuffix(".html")
        val titleText = doc.selectFirst("h1.lillie a")?.text() ?: "Unknown"
        recordRecentWork(id, titleText)
        val blockEntries = tagEntries(doc)
        val extraEntries = fetchGalleryJson(id)?.let { jsonEntries(it) }.orEmpty()
        val entries = (blockEntries + extraEntries).distinctBy { it.english }
        return SManga.create().apply {
            title = titleText
            url = "/galleries/$id"
            artist = doc.select(".artist-list li a").joinToString { it.text() }
            author = artist
            genre = entries.map { it.chip }.distinct().joinToString(", ")
            description = buildString {
                doc.select(".series-list li a").firstOrNull()?.text()
                    ?.takeIf { it.isNotEmpty() }?.let { append("系列：$it\n") }
                doc.select("tr").forEach { row ->
                    val label = row.selectFirst("td")?.text() ?: return@forEach
                    val value = row.select("td").getOrNull(1)?.text() ?: return@forEach
                    when (label) {
                        "Type" -> append("类型：$value\n")
                        "Language" -> append("语言：$value\n")
                    }
                }
                val grouped = groupedTags(entries)
                if (grouped.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(grouped)
                }
                if (Translations.isReady) {
                    append("\n\n标签译名来自 EhTagTranslation（CC BY-NC-SA）")
                }
            }
            status = SManga.COMPLETED
            thumbnail_url = doc.selectFirst(".dj-img1 img, .cg-img1 img")?.attr("data-src")
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?.replace("//tn.hitomi.la/", "//tn.gold-usergeneratedcontent.net/")
        }
    }

    private fun decodeUrl(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private data class TagEntry(
        val namespace: String,
        val name: String,
        val english: String,
        val chip: String,
    )

    private fun makeEntry(namespace: String, rawName: String): TagEntry {
        val name = rawName.trim()
        val english = "$namespace:$name"
        val chinese = Translations.translate(english).trim()
        val chip = if (chinese.isNotEmpty() &&
            !chinese.equals(english, ignoreCase = true) &&
            !chinese.equals(name, ignoreCase = true)
        ) {
            "$chinese ($english)"
        } else {
            english
        }
        return TagEntry(namespace, name, english, chip)
    }

    private fun tagEntries(doc: Document): List<TagEntry> {
        val entries = mutableListOf<TagEntry>()

        fun addHref(href: String) {
            var path = href.removeSuffix("-all.html").removeSuffix(".html").removePrefix("/")
            if (path.isEmpty()) return
            when {
                path.startsWith("tag/") -> {
                    val decoded = decodeUrl(path.removePrefix("tag/"))
                    if (decoded.contains(':')) {
                        entries.add(
                            makeEntry(
                                decoded.substringBefore(':').lowercase(Locale.ROOT),
                                decoded.substringAfter(':'),
                            ),
                        )
                    } else {
                        entries.add(makeEntry("tag", decoded))
                    }
                }
                path.startsWith("series/") -> entries.add(makeEntry("series", decodeUrl(path.removePrefix("series/"))))
                path.startsWith("character/") -> entries.add(makeEntry("character", decodeUrl(path.removePrefix("character/"))))
                path.startsWith("artist/") -> entries.add(makeEntry("artist", decodeUrl(path.removePrefix("artist/"))))
                path.startsWith("group/") -> entries.add(makeEntry("group", decodeUrl(path.removePrefix("group/"))))
                path.startsWith("type/") -> entries.add(makeEntry("type", decodeUrl(path.removePrefix("type/"))))
                path.startsWith("language/") -> entries.add(makeEntry("language", decodeUrl(path.removePrefix("language/"))))
            }
        }

        for (el in doc.select(".relatedtags li a")) addHref(el.attr("href"))

        for (el in doc.select(".artist-list li a")) {
            val href = el.attr("href")
            val name = if (href.contains("/artist/")) {
                decodeUrl(href.substringAfter("/artist/").substringBefore("-all.html").substringBefore(".html"))
            } else {
                el.text().trim()
            }
            if (name.isNotBlank()) entries.add(makeEntry("artist", name))
        }

        for (el in doc.select(".series-list li a")) {
            val href = el.attr("href")
            val name = if (href.contains("/series/")) {
                decodeUrl(href.substringAfter("/series/").substringBefore("-all.html").substringBefore(".html"))
            } else {
                el.text().trim()
            }
            if (name.isNotBlank()) entries.add(makeEntry("series", name))
        }

        for (row in doc.select("tr")) {
            val cells = row.select("td")
            if (cells.size < 2) continue
            val label = cells[0].text().trim()
            val link = cells[1].selectFirst("a") ?: continue
            val href = link.attr("href")
            when (label) {
                "Series" -> {
                    val name = decodeUrl(href.substringAfter("/series/").substringBefore("-all.html").substringBefore(".html"))
                    if (name.isNotBlank()) entries.add(makeEntry("series", name))
                }
                "Type" -> {
                    val name = decodeUrl(href.substringAfter("/type/").substringBefore("-all.html").substringBefore(".html"))
                    if (name.isNotBlank()) entries.add(makeEntry("type", name))
                }
                "Language" -> {
                    val lang = when {
                        href.contains("/index-") -> href.substringAfter("/index-").substringBefore(".html")
                        href.contains("/language/") -> href.substringAfter("/language/").substringBefore("-all.html").substringBefore(".html")
                        else -> ""
                    }
                    if (lang.isNotBlank()) entries.add(makeEntry("language", decodeUrl(lang)))
                }
            }
        }

        return entries.distinctBy { it.english }
    }

    private fun fetchGalleryJson(id: String): JSONObject? {
        if (id.isBlank()) return null
        return try {
            val response = client.newCall(
                GET("$ltnUrl/galleries/$id.js", headersBuilder().build()),
            ).execute()
            if (!response.isSuccessful) return null
            parseGalleryJs(response.body?.string() ?: return null)
        } catch (_: Exception) {
            null
        }
    }

    private fun jsonEntries(obj: JSONObject): List<TagEntry> {
        val entries = mutableListOf<TagEntry>()

        obj.optString("type").takeIf { it.isNotBlank() }?.let { entries.add(makeEntry("type", it)) }
        obj.optString("language").takeIf { it.isNotBlank() }?.let { entries.add(makeEntry("language", it)) }

        val arrays = listOf(
            Triple("artists", "artist", "artist"),
            Triple("groups", "group", "group"),
            Triple("parodys", "parody", "series"),
            Triple("characters", "character", "character"),
        )
        for ((arrayKey, field, namespace) in arrays) {
            val array = obj.optJSONArray(arrayKey) ?: continue
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString(field).trim()
                if (name.isNotBlank()) entries.add(makeEntry(namespace, name))
            }
        }

        val tags = obj.optJSONArray("tags")
        if (tags != null) {
            for (i in 0 until tags.length()) {
                val tag = tags.optJSONObject(i) ?: continue
                val name = tag.optString("tag").trim()
                if (name.isBlank()) continue
                val namespace = when {
                    tag.optString("female") == "1" -> "female"
                    tag.optString("male") == "1" -> "male"
                    else -> "tag"
                }
                entries.add(makeEntry(namespace, name))
            }
        }

        return entries.distinctBy { it.english }
    }

    private fun groupedTags(entries: List<TagEntry>): String {
        val groups = LinkedHashMap<String, MutableList<String>>()
        for (entry in entries) {
            val header = when (entry.namespace) {
                "female" -> "女性"
                "male" -> "男性"
                "tag" -> "标签"
                "series" -> "原作"
                "character" -> "角色"
                "artist" -> "画师"
                "group" -> "团队"
                "type" -> "类型"
                "language" -> "语言"
                else -> "其它"
            }
            groups.getOrPut(header) { mutableListOf() }
                .add(Translations.translate(entry.english))
        }
        return groups.entries.joinToString("\n") { (header, values) ->
            "【$header】${values.distinct().joinToString("、")}"
        }
    }

    // ======================== 章节 ========================

    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> {
        val doc = Jsoup.parse(response.body!!.string())
        val href = doc.selectFirst("h1.lillie a")?.attr("href") ?: ""
        val id = href.substringAfterLast('-').removeSuffix(".html")
        val title = doc.selectFirst("h1.lillie a")?.text() ?: "Chapter 1"
        return listOf(
            SChapter.create().apply {
                name = title
                url = "/reader/$id.html"
                chapter_number = 1f
                date_upload = try {
                    val dateText = doc.selectFirst("p.dj-date, p.cg-date, .date")?.text()?.trim() ?: ""
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ssX", Locale.ENGLISH).parse(dateText)?.time ?: 0L
                } catch (_: Exception) {
                    0L
                }
            },
        )
    }

    // ======================== 页 ========================

    override fun pageListRequest(chapter: SChapter): Request {
        val id = chapter.url.removePrefix("/reader/").removeSuffix(".html")
        return GET(
            "$ltnUrl/galleries/$id.js",
            headersBuilder().set("Referer", "$baseUrl/reader/$id.html").build(),
        )
    }

    override fun pageListParse(response: Response): List<Page> {
        val gg = fetchGg()
        val js = if (response.isSuccessful) {
            response.body!!.string()
        } else {
            val id = response.request.url.pathSegments.last().removeSuffix(".js")
            client.newCall(
                GET("$ltnUrl/galleries/$id.js", headersBuilder().build()),
            ).execute().body?.string() ?: return emptyList()
        }
        val obj = parseGalleryJs(js)
        val galleryId = obj.optString("id")
        val files = obj.optJSONArray("files") ?: return emptyList()

        return (0 until files.length()).map { i ->
            val file = files.getJSONObject(i)
            val hash = file.optString("hash")
            val name = file.optString("name")
            val hasWebp = file.optInt("haswebp") == 1
            val hasAvif = file.optInt("hasavif") == 1
            Page(i, "$baseUrl/reader/$galleryId.html", buildImageUrl(hash, name, hasWebp, hasAvif, gg))
        }
    }

    override fun imageUrlParse(response: Response) =
        throw UnsupportedOperationException("Not used.")

    override fun imageRequest(page: Page): Request =
        GET(page.imageUrl!!, headersBuilder().set("Referer", "$baseUrl/reader/").build())

    // ======================== 筛选器 ========================

    override fun getFilterList(): FilterList {
        val defaultSort = configuredSort()
        return FilterList(
            Filter.Header("按字段搜索（留空忽略）"),
            SeriesFilter(),
            ArtistFilter(),
            CharacterFilter(),
            Filter.Separator(),
            LanguageFilter(),
            SortFilter(defaultSort),
            Filter.Separator(),
            Filter.Header("或按类型筛选"),
            TypeFilter(),
            Filter.Separator(),
            Filter.Header("屏蔽词（搜索时排除，需写标签）"),
            BlockFilter(),
        )
    }

    class SeriesFilter : Filter.Text("系列")
    class ArtistFilter : Filter.Text("画师")
    class CharacterFilter : Filter.Text("角色")

    class LanguageFilter : Filter.Select<String>(
        "语言",
        arrayOf("全部", "英语", "西班牙语", "中文", "日语"),
    )

    class SortFilter(defaultIndex: Int = 0) : Filter.Sort(
        "排序",
        arrayOf("日期添加", "日期发布", "今日热门", "本周热门", "本月热门", "本年热门"),
        Filter.Sort.Selection(defaultIndex.coerceIn(0, 5), false),
    )

    class TypeFilter : Filter.Select<String>(
        "类型",
        arrayOf("全部", "同人志", "漫画", "画师CG", "游戏CG", "图集", "动画"),
    )

    class BlockFilter : Filter.Text("屏蔽标签（逗号/空格分隔）")

    // ======================== 多标签 / 屏蔽 ========================

    private data class SearchTerm(
        val negative: Boolean,
        val area: String,
        val value: String,
        val sorted: Boolean,
    )

    private val whitespace = Regex("\\s+")
    private val chipTagPattern = Regex("""(\S*)\s*[（(]\s*([^）)]+?)\s*[）)]""")
    private val chipPrefixes = listOf(
        "female:", "male:", "tag:", "series:", "character:", "artist:", "group:", "type:", "language:",
    )
    private val namespaces = setOf(
        "female", "male", "tag", "series", "character", "artist", "group", "type", "language",
    )

    private fun normalizeChips(query: String): String {
        val normalized = query.replace("%20", " ").replace('+', ' ')
        return chipTagPattern.replace(normalized) { match ->
            val label = match.groupValues[1]
            val inner = match.groupValues[2].trim()
            if (chipPrefixes.any { inner.startsWith(it) }) {
                val minus = if (label.startsWith("-")) "-" else ""
                " $minus$inner "
            } else {
                match.value
            }
        }
    }

    private fun splitTerms(raw: String): List<String> {
        val tokens = raw.trim().split(whitespace).filter { it.isNotBlank() }
        val terms = mutableListOf<String>()
        val builder = StringBuilder()
        var joining = false

        fun flush() {
            if (builder.isNotEmpty()) {
                terms.add(builder.toString())
                builder.clear()
            }
            joining = false
        }

        var pendingNegative = false
        for (rawToken in tokens) {
            if (rawToken == "-") {
                pendingNegative = true
                continue
            }
            val token = if (pendingNegative) "-$rawToken" else rawToken
            pendingNegative = false

            val body = token.removePrefix("-")
            val namespace = if (body.contains(':')) {
                body.substringBefore(':').lowercase(Locale.ROOT)
            } else {
                ""
            }
            val namespaced = body.contains(':') && namespace in namespaces

            if (namespaced) {
                flush()
                builder.append(token)
                joining = true
            } else if (token.startsWith("-")) {
                flush()
                terms.add(token)
            } else if (joining) {
                builder.append(' ').append(token)
            } else {
                terms.add(token)
            }
        }
        flush()
        return terms
    }

    private fun parseTerms(raw: String): List<SearchTerm> {
        if (raw.isBlank()) return emptyList()
        return splitTerms(raw).filter { it.isNotBlank() }.map { token ->
            var value = token.trim()
            val negative = value.startsWith("-")
            if (negative) value = value.removePrefix("-")
            value = value.replace("%20", " ").replace('+', ' ').replace('_', ' ').trim()
            if (value.isEmpty()) return@map SearchTerm(negative, "title", "", false)

            if (!value.contains(':')) {
                val reverse = Translations.toEnglish(value)
                if (reverse != null) {
                    return@map SearchTerm(negative, reverse.area, reverse.tag, false)
                }
                if (negative) {
                    val lower = value.lowercase(Locale.ROOT)
                    for (candidate in listOf("female:$lower", "male:$lower", "tag:$lower")) {
                        val tagTerm = SearchTerm(true, "tag", candidate, false)
                        if (tagExists(tagPath(tagTerm, "", "all"))) {
                            return@map tagTerm
                        }
                    }
                }
                return@map SearchTerm(negative, "title", value.lowercase(Locale.ROOT), false)
            }

            val namespace = value.substringBefore(':').lowercase(Locale.ROOT)
            val name = value.substringAfter(':').trim().lowercase(Locale.ROOT)
            when (namespace) {
                "female", "male" -> SearchTerm(negative, "tag", "$namespace:$name", false)
                "tag" -> SearchTerm(negative, "tag", name, false)
                "series" -> SearchTerm(negative, "series", name, false)
                "character" -> SearchTerm(negative, "character", name, false)
                "artist" -> SearchTerm(negative, "artist", name, false)
                "group" -> SearchTerm(negative, "group", name, false)
                "type" -> SearchTerm(negative, "type", name, false)
                "language" -> SearchTerm(negative, "language", name, false)
                else -> SearchTerm(negative, "tag", name, false)
            }
        }
    }

    private fun parseBlockTerms(raw: String): List<SearchTerm> {
        if (raw.isBlank()) return emptyList()
        return raw.split(",", "，", "\n", "\r")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .flatMap { parseTerms(normalizeChips(it)) }
            .filter { it.area != "title" }
            .map { it.copy(negative = true) }
    }

    private fun encodeSegment(value: String): String =
        runCatching { URLEncoder.encode(value, "UTF-8").replace("+", "%20") }
            .getOrDefault(value.replace(" ", "%20"))

    private fun encodeTagValue(value: String): String {
        val prefix = when {
            value.startsWith("female:") -> "female:"
            value.startsWith("male:") -> "male:"
            else -> ""
        }
        val name = if (prefix.isNotEmpty()) value.removePrefix(prefix) else value
        return prefix + encodeSegment(name)
    }

    private fun languagePath(language: String, sortPrefix: String): String {
        val value = encodeSegment(language.lowercase(Locale.ROOT))
        return when {
            sortPrefix.startsWith("popular/") ->
                "popular/${sortPrefix.removePrefix("popular/").removeSuffix("/")}-$value.nozomi"
            sortPrefix == "date/published/" -> "date/published-$value.nozomi"
            else -> "index-$value.nozomi"
        }
    }

    private fun tagPath(term: SearchTerm, sortPrefix: String, lang: String): String {
        val value = encodeTagValue(term.value)
        val suffix = "-$lang.nozomi"
        return when (term.area) {
            "series" -> "series/$sortPrefix$value$suffix"
            "character" -> "character/$sortPrefix$value$suffix"
            "artist" -> "artist/$sortPrefix$value$suffix"
            "group" -> "group/$sortPrefix$value$suffix"
            "type" -> "type/$sortPrefix$value$suffix"
            else -> "tag/$sortPrefix$value$suffix"
        }
    }

    private fun fetchTermIds(term: SearchTerm, lang: String, sortPrefix: String): List<Int> {
        if (term.area == "title") {
            return titleSearch(term.value) ?: emptyList()
        }
        val path = tagPath(term, sortPrefix, lang)
        val key = "$lang|$sortPrefix|$path"
        synchronized(termCache) {
            termCache[key]?.let { return it }
        }
        val bytes = fetchTermBytes(path) ?: return emptyList()
        val ids = parseNozomiBinary(bytes)
        synchronized(termCache) {
            if (termCache.size >= 8) termCache.clear()
            termCache[key] = ids
        }
        return ids
    }

    private fun termSize(term: SearchTerm, lang: String): Long? =
        urlSize("$ltnUrl/${tagPath(term, "", lang)}")

    private fun tagExists(path: String): Boolean =
        urlSize("$ltnUrl/$path") != null

    private fun urlSize(url: String): Long? {
        val request = Request.Builder()
            .url(url)
            .head()
            .headers(headersBuilder().build())
            .build()
        return try {
            termClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.header("Content-Length")?.toLongOrNull()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFullBytes(url: String): ByteArray? {
        val response = termClient.newCall(
            GET(url, headersBuilder().build()),
        ).execute()
        return if (response.isSuccessful || response.code == 206) {
            response.body?.bytes()
        } else {
            null
        }
    }

    /**
     * 大索引（>512KB）按 512KB 分块并行下载，避免慢速网络下整份串行下载超时。
     */
    private fun fetchTermBytes(path: String): ByteArray? {
        val url = "$ltnUrl/$path"
        val size = urlSize(url) ?: return fetchFullBytes(url)
        if (size <= 512L * 1024) return fetchFullBytes(url)

        val chunk = 512L * 1024
        val count = ((size + chunk - 1) / chunk).toInt()
        val pool = Executors.newFixedThreadPool(minOf(count, 4))
        val futures = (0 until count).map { index ->
            pool.submit(
                Callable {
                    val start = index * chunk
                    val end = minOf(start + chunk - 1, size - 1)
                    fetchRange(termClient, url, start, end)
                },
            )
        }
        val parts = futures.map { it.get() }
        pool.shutdown()

        if (parts.any { it == null || it.isEmpty() }) {
            return fetchFullBytes(url)
        }
        val total = parts.filterNotNull().sumOf { it.size }
        val out = ByteArray(total)
        var position = 0
        for (part in parts) {
            val bytes = part ?: return fetchFullBytes(url)
            bytes.copyInto(out, position)
            position += bytes.size
        }
        return out
    }

    /**
     * 两个标签求交集时，下载小的那个当过滤集合，按 128KB 流式读大的那个，
     * 凑够当前页就停。loli(803KB) + pregnant(243KB) 通常只读 243KB + 128KB。
     */
    private fun streamTwoTagSearch(
        page: Int,
        first: SearchTerm,
        second: SearchTerm,
        lang: String,
        sortPrefix: String,
    ): Request? {
        val firstSize = termSize(first, lang) ?: return null
        val secondSize = termSize(second, lang) ?: return null

        val streamTerm: SearchTerm
        val memberTerm: SearchTerm
        if (firstSize >= secondSize) {
            streamTerm = first
            memberTerm = second
        } else {
            streamTerm = second
            memberTerm = first
        }

        val members = fetchTermIds(memberTerm, lang, "").toHashSet()
        if (members.isEmpty()) return null

        val key = buildString {
            append(lang).append('|').append(sortPrefix).append('|')
            append(first.area).append(':').append(first.value).append('|')
            append(second.area).append(':').append(second.value)
        }
        val path = tagPath(
            streamTerm,
            if (streamTerm.area == first.area && streamTerm.value == first.value) sortPrefix else "",
            lang,
        )
        val cache = streamCache?.takeIf { it.key == key && it.path == path }
            ?: StreamCache(key, path).also { streamCache = it }

        synchronized(cache) {
            val needed = (page - 1) * pageSize + pageSize + 1
            val chunk = 128L * 1024
            while (cache.ids.size < needed && !cache.eof) {
                val bytes = try {
                    fetchRange(streamClient, "$ltnUrl/${cache.path}", cache.offset, cache.offset + chunk - 1)
                } catch (_: Exception) {
                    null
                } ?: break
                if (bytes.isEmpty()) {
                    cache.eof = true
                    break
                }
                for (id in parseNozomiBinary(bytes)) {
                    if (id in members) cache.ids.add(id)
                }
                cache.offset += bytes.size
                if (bytes.size < chunk) cache.eof = true
            }
        }

        val start = (page - 1) * pageSize
        pendingIds = cache.ids.drop(start).take(pageSize)
        pendingHasNext = cache.ids.size > start + pageSize || !cache.eof
        return GET("$ltnUrl/index-all.nozomi", headersBuilder().add("Range", "bytes=0-3").build())
    }

    private data class BlockInfo(val manga: SManga, val tags: Set<String>)

    private fun searchTagKey(term: SearchTerm): String? = when (term.area) {
        "tag" -> if (term.value.contains(':')) term.value else "tag:${term.value}"
        "series", "character", "artist", "group", "type", "language" -> "${term.area}:${term.value}"
        else -> null
    }

    private fun emptyPageRequest(): Request {
        pendingIds = emptyList()
        pendingHasNext = false
        return GET("$ltnUrl/index-all.nozomi", headersBuilder().add("Range", "bytes=0-3").build())
    }

    /**
     * 复杂查询不再下载完整的大标签索引，而是从第一个标签的排序结果里逐批取候选，
     * 抓 galleryblock 直接核对标签/标题/排除项，凑够当前页就停。
     */
    private fun candidateSearch(
        page: Int,
        positives: List<SearchTerm>,
        negatives: List<SearchTerm>,
        lang: String,
        sortPrefix: String,
    ): Request? {
        val base = positives.firstOrNull { it.area != "title" } ?: return null

        for (term in positives) {
            if (term.area != "title" && !tagExists(tagPath(term, "", lang))) {
                return emptyPageRequest()
            }
        }

        val path = tagPath(base, sortPrefix, lang)
        if (!tagExists(path)) return emptyPageRequest()

        val otherTags = positives.filter { it !== base }.mapNotNull { searchTagKey(it) }
        val negativeTags = negatives.mapNotNull { searchTagKey(it) }
        val titleSets = positives.filter { it.area == "title" }.map { term ->
            titleSearch(term.value)?.toHashSet() ?: return emptyPageRequest()
        }
        val negativeTitleSets = negatives.filter { it.area == "title" }.map { term ->
            titleSearch(term.value)?.toHashSet() ?: emptySet()
        }

        val key = buildString {
            append(lang).append('|').append(sortPrefix).append('|')
            positives.forEach { append(it.area).append(':').append(it.value).append('+') }
            append('|')
            negatives.forEach { append(it.area).append(':').append(it.value).append('-') }
        }
        val cache = candidateCache?.takeIf { it.key == key && it.path == path }
            ?: CandidateCache(key, path).also { candidateCache = it }

        val needed = (page - 1) * pageSize + pageSize + 1
        val deadline = System.currentTimeMillis() + 12_000

        synchronized(cache) {
            while (cache.matched.size < needed && !cache.eof &&
                System.currentTimeMillis() < deadline
            ) {
                val ids = readCandidateIds(cache) ?: break
                if (ids.isEmpty()) {
                    cache.eof = true
                    break
                }
                for ((id, info) in fetchBlockInfos(ids)) {
                    if (info == null) continue
                    if (otherTags.any { it !in info.tags }) continue
                    if (negativeTags.any { it in info.tags }) continue
                    if (titleSets.any { id !in it }) continue
                    if (negativeTitleSets.any { id in it }) continue
                    cache.matched.add(id)
                    blockCache[id] = info.manga
                }
            }
        }

        val start = (page - 1) * pageSize
        pendingIds = cache.matched.drop(start).take(pageSize)
        pendingHasNext = cache.matched.size > start + pageSize || !cache.eof
        return GET("$ltnUrl/index-all.nozomi", headersBuilder().add("Range", "bytes=0-3").build())
    }

    private fun readCandidateIds(cache: CandidateCache): List<Int>? {
        val count = 32
        val start = cache.offset
        val end = start + count * 4L - 1
        val bytes = try {
            fetchRange(termClient, "$ltnUrl/${cache.path}", start, end)
        } catch (_: Exception) {
            null
        } ?: return null
        if (bytes.isEmpty()) {
            cache.eof = true
            return emptyList()
        }
        cache.offset += bytes.size
        if (bytes.size < count * 4) cache.eof = true
        return parseNozomiBinary(bytes)
    }

    private fun fetchBlockInfos(ids: List<Int>): List<Pair<Int, BlockInfo?>> {
        val pool = Executors.newFixedThreadPool(minOf(ids.size, 5).coerceAtLeast(1))
        val tasks = ids.map { id ->
            Callable { id to fetchBlockInfo(id) }
        }
        val futures = pool.invokeAll(tasks, 10, TimeUnit.SECONDS)
        val results = mutableListOf<Pair<Int, BlockInfo?>>()
        for (future in futures) {
            if (future.isCancelled) continue
            runCatching { results.add(future.get()) }
        }
        pool.shutdownNow()
        return results
    }

    private fun fetchBlockInfo(id: Int): BlockInfo? {
        val response = try {
            blockClient.newCall(
                GET("$ltnUrl/galleryblock/$id.html", headersBuilder().build()),
            ).execute()
        } catch (_: Exception) {
            return null
        }
        if (!response.isSuccessful) return null
        val doc = Jsoup.parse(response.body?.string() ?: return null)
        return BlockInfo(
            parseGalleryBlockDoc(id, doc),
            tagEntries(doc).map { it.english }.toSet(),
        )
    }

    private fun complexSearch(
        page: Int,
        positives: List<SearchTerm>,
        negatives: List<SearchTerm>,
        lang: String,
        sortPrefix: String,
    ): Request {
        val key = buildString {
            append(lang).append('|').append(sortPrefix).append('|')
            positives.forEach { append(it.area).append(':').append(it.value).append('+') }
            append('|')
            negatives.forEach { append(it.area).append(':').append(it.value).append('-') }
        }
        val cached = multiSearchCache?.takeIf { it.first == key }?.second
        val ids = cached ?: run {
            val basePrefix = if (positives.first().area != "title") sortPrefix else ""
            val pool = Executors.newFixedThreadPool(
                minOf(positives.size + negatives.size, 4).coerceAtLeast(1),
            )
            val futures = mutableListOf<java.util.concurrent.Future<List<Int>>>()
            positives.forEachIndexed { index, term ->
                futures.add(
                    pool.submit(
                        Callable { fetchTermIds(term, lang, if (index == 0) basePrefix else "") },
                    ),
                )
            }
            negatives.forEach { term ->
                futures.add(pool.submit(Callable { fetchTermIds(term, lang, "") }))
            }
            val sets = futures.map { it.get() }
            pool.shutdown()

            val positiveSets = sets.take(positives.size)
            val negativeSets = sets.drop(positives.size)
            var result = positiveSets.first()
            for (set in positiveSets.drop(1)) {
                val member = set.toHashSet()
                result = result.filter { it in member }
            }
            for ((index, set) in negativeSets.withIndex()) {
                val term = negatives[index]
                if (set.isEmpty() && term.area != "title") {
                    val size = urlSize("$ltnUrl/${tagPath(term, "", lang)}")
                    if (size == null || size > 4) {
                        // 标签不存在或排除集合没下下来，宁可返回空，也不能把被屏蔽的标签放出来
                        return emptyPageRequest()
                    }
                }
                val member = set.toHashSet()
                result = result.filter { it !in member }
            }
            multiSearchCache = Pair(key, result)
            result
        }
        val start = (page - 1) * pageSize
        pendingIds = ids.drop(start).take(pageSize)
        pendingHasNext = ids.size > start + pageSize
        return GET("$ltnUrl/index-all.nozomi", headersBuilder().add("Range", "bytes=0-3").build())
    }

    // ======================== 列表解析 ========================

    private fun idsToMangasPage(ids: List<Int>, hasNext: Boolean): MangasPage {
        if (ids.isEmpty()) return MangasPage(emptyList(), false)

        val missing = ids.filter { !blockCache.containsKey(it) }
        if (missing.isNotEmpty()) {
            for ((id, info) in fetchBlockInfos(missing)) {
                if (info != null) blockCache[id] = info.manga
            }
        }

        val rules = mangaBlacklistRules()
        var mangas = ids.mapNotNull { blockCache.remove(it) }
            .filter { !isBlockedManga(it, rules) }

        val (minPages, maxPages) = pageRange(appPrefs())
        if (minPages > 0 || maxPages > 0) {
            val countIds = mangas.mapNotNull { manga ->
                manga.url.substringAfterLast('/').filter { it.isDigit() }.toIntOrNull()
            }
            fetchPageCounts(countIds)
            mangas = mangas.filter { manga ->
                val id = manga.url.substringAfterLast('/').filter { it.isDigit() }.toIntOrNull()
                val pages = id?.let { pageCountCache[it] }
                pages == null || (
                    (minPages == 0 || pages >= minPages) &&
                        (maxPages == 0 || pages <= maxPages)
                    )
            }
        }
        return MangasPage(mangas, hasNext)
    }

    private fun nozomiParse(response: Response): MangasPage {
        if (!response.isSuccessful) return MangasPage(emptyList(), false)
        val ids = parseNozomiBinary(response.body!!.bytes())
        return idsToMangasPage(ids, ids.size == pageSize)
    }

    private fun parseGalleryBlock(id: Int, response: Response): SManga {
        val doc = Jsoup.parse(response.body!!.string())
        return parseGalleryBlockDoc(id, doc)
    }

    private fun parseGalleryBlockDoc(id: Int, doc: Document): SManga {
        return SManga.create().apply {
            url = "/galleries/$id"
            title = doc.selectFirst("h1.lillie a")?.text() ?: "Gallery #$id"
            thumbnail_url = doc.selectFirst(".dj-img1 img, .cg-img1 img")?.attr("data-src")
                ?.let { if (it.startsWith("//")) "https:$it" else it }
                ?.replace("//tn.hitomi.la/", "//tn.gold-usergeneratedcontent.net/")
        }
    }

    private fun nozomiRequest(path: String, page: Int): Request {
        val start = (page - 1) * pageSize * 4
        val end = start + pageSize * 4 - 1
        return GET(
            "$ltnUrl/$path",
            headersBuilder().add("Range", "bytes=$start-$end").build(),
        )
    }

    private fun parseNozomiBinary(bytes: ByteArray): List<Int> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val ids = mutableListOf<Int>()
        while (buffer.remaining() >= 4) ids.add(buffer.int)
        return ids
    }

    private fun parseGalleryJs(js: String): JSONObject {
        val cleaned = js.trim()
            .removePrefix("var galleryinfo = ")
            .removePrefix("let galleryinfo = ")
            .removePrefix("const galleryinfo = ")
            .trimEnd(';', '\n', '\r', ' ')
        return JSONObject(cleaned)
    }

    private data class GgData(val b: String, val mCases: Set<Int>, val oDefault: Int)

    private fun fetchGg(): GgData {
        val js = client.newCall(
            GET("$ltnUrl/gg.js", headersBuilder().set("Referer", baseUrl).build()),
        ).execute().body?.string() ?: return GgData("", emptySet(), 0)
        val b = Regex("""b:\s*'([^']+)'""").find(js)?.groupValues?.get(1) ?: ""
        val mCases = Regex("""case\s+(\d+):""").findAll(js)
            .map { it.groupValues[1].toInt() }.toSet()
        val oDefault = Regex("""var o = (\d)""").find(js)?.groupValues?.get(1)?.toInt() ?: 0
        return GgData(b, mCases, oDefault)
    }

    private fun ggS(hash: String): Int {
        val last3 = hash.takeLast(3)
        val g2 = last3.last().toString()
        val g1 = last3.dropLast(1)
        return (g2 + g1).toInt(16)
    }

    private fun buildImageUrl(
        hash: String,
        name: String,
        hasWebp: Boolean,
        hasAvif: Boolean,
        gg: GgData,
    ): String {
        if (hash.isEmpty()) return ""
        val s = ggS(hash)
        val m = if (s in gg.mCases) 1 - gg.oDefault else gg.oDefault
        val path = "${gg.b}$s/$hash"
        // 动画图（GIF）的 WebP 是动画 WebP（VP8X/ANIM），Tachimanga 能播；
        // AVIF 虽是 avis 动画，但它的阅读器通常只显示首帧。
        return "https://w${1 + m}.gold-usergeneratedcontent.net/$path.webp"
    }

    // ======================== 文字搜索的 B 树 ========================

    private fun titleSearch(query: String): List<Int>? {
        val now = System.currentTimeMillis()
        val cached = lastTitleIds
        if (lastTitleQuery == query && cached != null && now - lastTitleAt < 5 * 60_000L) {
            return cached
        }

        try {
            val words = query.trim().lowercase(Locale.ROOT).split("\\s+".toRegex()).filter { it.isNotEmpty() }
            if (words.isEmpty()) return null

            val version = galleriesIndexVersion?.takeIf { now - galleriesIndexFetchedAt < 10 * 60_000L }
                ?: client.newCall(
                    GET("$ltnUrl/galleriesindex/version?_=$now", headersBuilder().build()),
                ).execute().body?.string()?.trim()?.also {
                    galleriesIndexVersion = it
                    galleriesIndexFetchedAt = now
                } ?: return null

            val indexUrl = "$ltnUrl/galleriesindex/galleries.$version.index"
            val dataUrl = "$ltnUrl/galleriesindex/galleries.$version.data"
            val md = MessageDigest.getInstance("SHA-256")

            val firstKey = md.digest(words[0].toByteArray(Charsets.UTF_8)).take(4).toByteArray()
            val firstRef = bTreeNodeSearch(indexUrl, firstKey) ?: return emptyList()
            val firstIds = fetchAllIds(dataUrl, firstRef.first, firstRef.second)
            val resultSet = firstIds.toHashSet()

            for (i in 1 until words.size) {
                if (resultSet.isEmpty()) return emptyList()
                val key = md.digest(words[i].toByteArray(Charsets.UTF_8)).take(4).toByteArray()
                val dataRef = bTreeNodeSearch(indexUrl, key) ?: return emptyList()
                resultSet.retainAll(fetchAllIds(dataUrl, dataRef.first, dataRef.second).toHashSet())
            }

            val result = firstIds.filter { it in resultSet }
            lastTitleQuery = query
            lastTitleIds = result
            lastTitleAt = now
            return result
        } catch (_: Exception) {
        }
        return null
    }

    private fun fetchAllIds(dataUrl: String, offset: Long, length: Int): List<Int> {
        val data = fetchRange(dataUrl, offset, offset + length - 1) ?: return emptyList()
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        if (buf.remaining() >= 4) buf.int
        return buildList { while (buf.remaining() >= 4) add(buf.int) }
    }

    private fun bTreeNodeSearch(indexUrl: String, key: ByteArray): Pair<Long, Int>? {
        var nodeAddress = 0L
        repeat(64) {
            val nodeData = fetchRange(indexUrl, nodeAddress, nodeAddress + 463) ?: return null
            val buf = ByteBuffer.wrap(nodeData).order(ByteOrder.BIG_ENDIAN)

            val numKeys = buf.int
            if (numKeys == 0) return null

            val keys = mutableListOf<ByteArray>()
            for (i in 0 until numKeys) {
                val keySize = buf.int
                if (keySize <= 0 || keySize > 32) return null
                val keyData = ByteArray(keySize)
                buf.get(keyData)
                keys.add(keyData)
            }

            val numDatas = buf.int
            val datas = mutableListOf<Pair<Long, Int>>()
            for (i in 0 until numDatas) {
                val offset = buf.long
                val length = buf.int
                datas.add(Pair(offset, length))
            }

            val subnodes = (0..16).map { buf.long }

            var nextAddr = 0L
            for (i in keys.indices) {
                val cmp = compareByteArrays(key, keys[i])
                when {
                    cmp == 0 -> return datas.getOrNull(i)
                    cmp < 0 -> {
                        nextAddr = subnodes.getOrElse(i) { 0L }
                        break
                    }
                    i == keys.lastIndex -> nextAddr = subnodes.getOrElse(i + 1) { 0L }
                }
            }
            if (nextAddr == 0L) return null
            nodeAddress = nextAddr
        }
        return null
    }

    private fun compareByteArrays(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private fun popularLang(filterLang: String, query: String): String {
        if (filterLang != "all") return filterLang
        var hasKana = false
        var hasHan = false
        for (ch in query) {
            when {
                ch in '぀'..'ヿ' -> hasKana = true
                ch in '一'..'鿿' -> hasHan = true
            }
        }
        return when {
            hasKana -> "japanese"
            hasHan -> "chinese"
            else -> "english"
        }
    }

    private fun fetchRange(url: String, start: Long, end: Long): ByteArray? =
        fetchRange(client, url, start, end)

    private fun fetchRange(httpClient: OkHttpClient, url: String, start: Long, end: Long): ByteArray? {
        val resp = httpClient.newCall(
            GET(url, headersBuilder().add("Range", "bytes=$start-$end").build()),
        ).execute()
        return if (resp.isSuccessful || resp.code == 206) resp.body?.bytes() else null
    }

    private fun resolveTagPath(query: String): String {
        try {
            val encoded = query.replace(" ", "_").replace("/", "slash").replace(".", "dot")
            val path = encoded.map { it.toString() }.joinToString("/")
            val resp = client.newCall(
                GET(
                    "https://tagindex.hitomi.la/global/$path.json",
                    headersBuilder().set("Referer", baseUrl).build(),
                ),
            ).execute()
            if (resp.isSuccessful) {
                val arr = org.json.JSONArray(resp.body?.string() ?: "[]")
                if (arr.length() > 0) {
                    val item = arr.getJSONArray(0)
                    val name = item.getString(0).replace(" ", "%20")
                    val namespace = item.getString(2)
                    return when (namespace) {
                        "female", "male" -> "tag/$namespace:$name-all.nozomi"
                        "tag", "" -> "tag/$name-all.nozomi"
                        else -> "$namespace/$name-all.nozomi"
                    }
                }
            }
        } catch (_: Exception) {
        }
        return "tag/${query.replace(" ", "%20")}-all.nozomi"
    }

    private fun withSort(rawPath: String, sortPrefix: String): String {
        if (sortPrefix.isEmpty()) return rawPath
        val slash = rawPath.indexOf('/')
        return if (slash >= 0) {
            rawPath.substring(0, slash + 1) + sortPrefix + rawPath.substring(slash + 1)
        } else {
            rawPath
        }
    }

    // ======================== 按热度重排文字搜索结果 ========================

    private class PopularCache(val path: String) {
        var data = IntArray(4096)
        var size = 0
        var offset = 0L

        @Volatile
        var eof = false

        fun addNozomi(bytes: ByteArray) {
            val count = bytes.size / 4
            if (size + count > data.size) {
                var capacity = data.size
                while (capacity < size + count) capacity *= 2
                data = data.copyOf(capacity)
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            while (buffer.remaining() >= 4) data[size++] = buffer.int
        }
    }

    private fun getPopularCache(path: String): PopularCache =
        popularCache?.takeIf { it.path == path }
            ?: PopularCache(path).also { popularCache = it }

    /**
     * 从热门 nozomi 的头部开始扫，直到凑够 [needed] 个标题匹配。
     * 每次读 2MB（约 52 万个 ID），最多 3 次就能扫完 5MB 的年榜；
     * 已下载的部分会留在 [PopularCache] 里，换关键词时不用重下。
     */
    private fun fillSortedIds(
        cache: PopularCache,
        titleIds: Set<Int>,
        needed: Int,
        deadline: Long,
    ): List<Int> {
        synchronized(cache) {
            val chunk = 2L * 1024 * 1024
            while (true) {
                val matches = ArrayList<Int>()
                for (i in 0 until cache.size) {
                    val id = cache.data[i]
                    if (id in titleIds) matches.add(id)
                }
                if (matches.size >= needed || cache.eof || System.currentTimeMillis() >= deadline) {
                    return matches
                }

                val bytes = try {
                    fetchRange(scanClient, "$ltnUrl/${cache.path}", cache.offset, cache.offset + chunk - 1)
                } catch (_: Exception) {
                    null
                } ?: return matches
                if (bytes.isEmpty()) {
                    cache.eof = true
                    return matches
                }
                cache.addNozomi(bytes)
                cache.offset += bytes.size
                if (bytes.size < chunk) cache.eof = true
            }
        }
    }
}

/**
 * 标签中文翻译。数据来自 EhTagTranslation（CC BY-NC-SA 3.0 CN），
 * 由 Venera 整理成按 namespace 分组、约 1MB 的 JSON。
 * 首次看详情时从 jsDelivr 拉取并常驻内存；失败则保持英文原文。
 */
private object Translations {
    private const val URL_CN = "https://raw.githubusercontent.com/venera-app/venera/master/assets/tags.json"
    private const val URL_CN_ALT = "https://cdn.jsdelivr.net/gh/venera-app/venera@master/assets/tags.json"
    private const val URL_TW = "https://raw.githubusercontent.com/venera-app/venera/master/assets/tags_tw.json"
    private const val URL_TW_ALT = "https://cdn.jsdelivr.net/gh/venera-app/venera@master/assets/tags_tw.json"

    @Volatile
    private var data: Map<String, Map<String, String>>? = null

    @Volatile
    private var reverseMap: Map<String, ReverseTag> = emptyMap()

    data class ReverseTag(val namespace: String, val area: String, val tag: String)

    @Volatile
    private var lastAttempt = 0L

    val isReady: Boolean get() = data != null

    private val traditional: Boolean by lazy {
        val locale = Locale.getDefault()
        locale.language == "zh" &&
            (locale.country == "TW" || locale.country == "HK" || locale.country == "MO")
    }

    fun ensureLoaded(client: OkHttpClient, headers: Headers) {
        if (data != null) return
        synchronized(this) {
            if (data != null) return

            data = loadBundled()
            if (data != null) return

            val now = System.currentTimeMillis()
            if (now - lastAttempt < 60_000L) return
            lastAttempt = now

            val urls = if (traditional) {
                listOf(URL_TW, URL_TW_ALT)
            } else {
                listOf(URL_CN, URL_CN_ALT)
            }
            for (url in urls) {
                try {
                    val resp = client.newCall(GET(url, headers)).execute()
                    if (!resp.isSuccessful) continue
                    val text = resp.body?.string() ?: continue
                    data = parse(text)
                    return
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun loadBundled(): Map<String, Map<String, String>>? {
        return try {
            val compressed = TagData.CHUNKS.joinToString("").decodeBase64() ?: return null
            val text = GZIPInputStream(ByteArrayInputStream(compressed.toByteArray()))
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            parse(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun parse(text: String): Map<String, Map<String, String>> {
        val root = JSONObject(text)
        val out = HashMap<String, Map<String, String>>()
        val reverse = HashMap<String, ReverseTag>()
        val priority = mapOf(
            "female" to 0,
            "male" to 1,
            "mixed" to 2,
            "other" to 3,
            "parody" to 4,
            "character" to 5,
            "artist" to 6,
            "group" to 7,
            "language" to 8,
        )
        val keys = root.keys()
        while (keys.hasNext()) {
            val namespace = keys.next()
            if (namespace == "rows") continue
            val obj = root.optJSONObject(namespace) ?: continue
            val inner = HashMap<String, String>(obj.length())
            val entries = obj.keys()
            while (entries.hasNext()) {
                val name = entries.next()
                val english = name.lowercase(Locale.ROOT).trim()
                val chinese = obj.optString(name).trim()
                inner[english] = chinese
                if (chinese.isEmpty() || chinese.equals(english, ignoreCase = true)) continue

                val reversed = when (namespace) {
                    "female" -> ReverseTag(namespace, "tag", "female:$english")
                    "male" -> ReverseTag(namespace, "tag", "male:$english")
                    "mixed", "other" -> ReverseTag(namespace, "tag", english)
                    "parody" -> ReverseTag(namespace, "series", english)
                    "character" -> ReverseTag(namespace, "character", english)
                    "artist" -> ReverseTag(namespace, "artist", english)
                    "group" -> ReverseTag(namespace, "group", english)
                    "language" -> ReverseTag(namespace, "language", english)
                    else -> null
                } ?: continue

                val existing = reverse[chinese]
                if (existing == null ||
                    (priority[namespace] ?: 99) < (priority[existing.namespace] ?: 99)
                ) {
                    reverse[chinese] = reversed
                }
            }
            out[namespace] = inner
        }
        reverseMap = reverse
        return out
    }

    fun toEnglish(name: String): ReverseTag? = reverseMap[name.trim()]

    fun translate(raw: String): String {
        val map = data ?: return raw
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).trim()
        val namespace = if (decoded.contains(':')) {
            decoded.substringBefore(':').lowercase(Locale.ROOT)
        } else {
            null
        }
        val name = (if (namespace != null) decoded.substringAfter(':') else decoded)
            .lowercase(Locale.ROOT)
            .trim()

        val table = when (namespace) {
            "female" -> map["female"]
            "male" -> map["male"]
            "series", "parody" -> map["parody"]
            "character" -> map["character"]
            "artist" -> map["artist"]
            "group" -> map["group"]
            "language" -> map["language"]
            "type" -> map["reclass"]
            else -> null
        }
        table?.get(name)?.let { return it }

        for (key in listOf("mixed", "other", "female", "male", "language", "parody", "character")) {
            map[key]?.get(name)?.let { return it }
        }
        return decoded
    }
}
