package eu.kanade.tachiyomi.data.pandachaika

import android.icu.text.Transliterator
import android.os.Build
import eu.kanade.tachiyomi.data.sync.CrossAppSearch
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Fork: search tuning and Japanese-title promotion for the Keiyoushi PandaChaika extension (`panda.chaika.moe`),
 * matching EhViewer's PandaChaika search behavior without modifying the installed extension APK.
 */
object PandaChaikaSupport {

    private const val MAX_TAG_WORDS = 4

    private val JAPANESE_TITLE_REGEX = Regex("""^Japanese Title:\s*(.+)$""", RegexOption.MULTILINE)
    private val ROMANIZED_TITLE_REGEX = Regex("""^Romanized Title:\s*(.+)$""", RegexOption.MULTILINE)
    private val CENSORED_SAIMIN_REGEX = Regex("""催[●〇○◯]|●●""")
    private val TOKEN_REGEX = Regex("""([-~])?(?:([A-Za-z]+):)?(?:"([^"]*)"?|(\S+))""")

    private val NAMESPACES = mapOf(
        "a" to "artist",
        "artist" to "artist",
        "c" to "character",
        "char" to "character",
        "character" to "character",
        "cos" to "cosplayer",
        "cosplayer" to "cosplayer",
        "f" to "female",
        "female" to "female",
        "g" to "group",
        "circle" to "group",
        "group" to "group",
        "l" to "language",
        "lang" to "language",
        "language" to "language",
        "loc" to "location",
        "location" to "location",
        "m" to "male",
        "male" to "male",
        "p" to "parody",
        "series" to "parody",
        "parody" to "parody",
        "pub" to "publisher",
        "publisher" to "publisher",
        "o" to "other",
        "other" to "other",
        "x" to "mixed",
        "mixed" to "mixed",
        "r" to "reclass",
        "reclass" to "reclass",
        "temp" to "temp",
    )

    private val SORT_VALUES = listOf(
        "public_date",
        "posted",
        "title",
        "title_jpn",
        "rating",
        "filecount",
        "filesize",
        "category",
    )

    private val TEXT_FILTER_TYPES = mapOf(
        "Tags" to "",
        "Male Tags" to "male",
        "Female Tags" to "female",
        "Artists" to "artist",
        "Parodies" to "parody",
        "Characters" to "character",
        "Reason" to "reason",
        "Uploader" to "uploader",
    )

    /**
     * Common Simplified / Traditional Chinese characters mapped to Japanese Shinjitai forms used in `title_jpn`
     * on `panda.chaika.moe`.
     */
    private val TO_JAPANESE_KANJI: Map<Char, Char> = buildMap {
        val pairs =
            "气気发髪变変样様续続单単关関乐楽图図处処对対归帰战戦岁歳恶悪济済广広扩拡铁鉄转転传伝买卖读読说说" +
                "隐隠缘縁泪涙剑剣药薬验験驿駅樱桜泽沢滨浜荣栄营営劳労觉覚权権欢歓观観黑黒弹弾姬姫惠恵险険检検" +
                "鸡鶏压圧围囲迟遅亚亜恼悩脑脳猎猟兽獣纤繊绘絵经経总総绿緑绳縄继継粹粋稳穏稻稲县県斋斎齐斉步歩" +
                "每毎涩渋满满濑瀬烧焼牺牲狱獄叠畳龙竜丝糸红紅绝絶听聴脏臓铺舗艺芸藏蔵萤蛍众衆霸覇译訳证証丰豊" +
                "赞賛边辺乡郷醉酔酿醸录録斗闘陷陥邻隣杂雑灵霊赖頼颜顔显顕类類饮飲骚騒面麺默默龄齢拜拝拔抜" +
                "择択据拠搜捜揭掲摇揺击撃摄摂拟擬晚晩晓暁栈桟齿歯杀殺渴渇溪渓泷滝汉漢为為烟煙圆円实実佛仏" +
                "假仮价価伪偽儿児剂剤劝勧收収团団垒塁坏壊奖奨娘嬢宽寛巢巣带帯厅庁废廃从従德徳应応怀懐戏戯插挿" +
                "举挙舍捨扫掃敌敵历暦查査壳殻净浄凉涼涉渉涡渦汤湯渔漁洁潔获獲现現疏疎瘦痩炮砲祸禍穗穂妆粧" +
                "学学园園姐姐妹妹爱愛恋恋纯純乱乱东東车車马馬鸟鳥岛島书書长長门門问問间間闻聞开開闭閉见見贝貝" +
                "贞貞负負财財责責贤賢败敗货貨质質贩販贪貪贫貧购購贮貯贯貫贰貳贱賤贴貼贵貴贷貸贸貿费費贺賀贼賊" +
                "樱桜櫻桜氣気學学園園戀恋處処劍剣樂楽澤沢髮髪圖図戰戦惡悪廣広轉転傳伝賣売讀読說説隱隠緣縁淚涙" +
                "藥薬驗験驛駅濱浜榮栄營営勞労覺覚權権歡歓觀観彈弾險険檢検壓圧圍囲遲遅惱悩腦脳獵猟獸獣纖繊繪絵" +
                "經経總総綠緑繩縄繼継穩穏縣県滿満燒焼犧犠疊畳龍竜絲糸絕絶聽聴臟臓藝芸螢蛍眾衆譯訳證証豐豊贊賛" +
                "邊辺鄉郷醉酔錄録鬥闘鄰隣雜雑靈霊賴頼顏顔顯顕騷騒默黙齡齢姉姉"
        pairs.chunked(2).forEach { pair ->
            if (pair.length == 2 && pair[0] != pair[1]) {
                put(pair[0], pair[1])
            }
        }
        put('姐', '姉')
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEEE, d MMM yyyy HH:mm (z)", Locale.ENGLISH)

    fun isPandaChaika(baseUrl: String, sourceName: String = ""): Boolean {
        val host = baseUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        if (host == "panda.chaika.moe" || (host != null && host.endsWith(".chaika.moe"))) {
            return true
        }
        return sourceName.equals("PandaChaika", ignoreCase = true)
    }

    fun isSpecialPrefixQuery(query: String): Boolean {
        val trimmed = query.trim()
        return trimmed.startsWith("id:") ||
            trimmed.startsWith("ehentai:") ||
            trimmed.startsWith("fakku:") ||
            trimmed.startsWith("source:")
    }

    /** Extracts `Japanese Title: ...` stored in a PandaChaika `SManga.description`. */
    fun extractJapaneseTitle(description: String?): String? {
        if (description.isNullOrBlank()) return null
        return JAPANESE_TITLE_REGEX.find(description)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Extracts `Romanized Title: ...` added when a Japanese title was promoted. */
    fun extractRomanizedTitle(description: String?): String? {
        if (description.isNullOrBlank()) return null
        return ROMANIZED_TITLE_REGEX.find(description)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Promotes the Japanese title over the romanized title when available, while preserving the romanized title
     * inside [description] so users and title matchers still have both.
     */
    fun preferJapaneseTitle(
        currentTitle: String,
        description: String?,
        fallbackJapaneseTitle: String? = null,
    ): Pair<String, String?> {
        val jpn = extractJapaneseTitle(description)
            ?: fallbackJapaneseTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: return currentTitle to description
        if (jpn == currentTitle) return currentTitle to description
        val existingRomaji = extractRomanizedTitle(description)
        val newDescription = when {
            description.isNullOrBlank() -> "Romanized Title: $currentTitle\nJapanese Title: $jpn"
            existingRomaji != null -> description
            JAPANESE_TITLE_REGEX.containsMatchIn(description) ->
                description.replaceFirst(
                    JAPANESE_TITLE_REGEX,
                    Regex.escapeReplacement("Romanized Title: $currentTitle\nJapanese Title: $jpn"),
                )
            else -> "$description\nRomanized Title: $currentTitle\nJapanese Title: $jpn"
        }
        return jpn to newDescription
    }

    fun applyPreferredTitle(manga: SManga, fallbackJapaneseTitle: String? = null): SManga {
        val rawTitle = runCatching { manga.title }.getOrDefault("")
        if (rawTitle.isBlank()) return manga
        val (newTitle, newDesc) = preferJapaneseTitle(rawTitle, manga.description, fallbackJapaneseTitle)
        if (newTitle != rawTitle) {
            manga.title = newTitle
        }
        if (newDesc != manga.description) {
            manga.description = newDesc
        }
        return manga
    }

    data class ParsedQuery(
        val title: String?,
        val tags: List<String>,
        val uploader: String?,
        val hasExplicitLanguage: Boolean,
    )

    /**
     * Parses E-Hentai style search tokens (`artist:xxx`, `a:xxx`, `f:"mind control$"`, `uploader:xxx`, `-tag`)
     * into PandaChaika `/search/` query parameters.
     */
    fun parseQuery(rawQuery: String): ParsedQuery {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return ParsedQuery(null, emptyList(), null, false)

        val words = mutableListOf<String>()
        val tags = mutableListOf<String>()
        var uploader: String? = null
        var hasExplicitLanguage = false

        for (match in TOKEN_REGEX.findAll(trimmed)) {
            val (prefix, ns, quoted, bare) = match.destructured
            val raw = quoted.ifEmpty { bare }
            val exact = raw.endsWith("$")
            val value = raw.trim('$', '*', ' ').trim()
            if (value.isEmpty()) continue
            if (prefix == "~") continue // PandaChaika has no OR operator
            val negated = prefix == "-"
            val namespace = ns.lowercase(Locale.ROOT)
            when {
                namespace == "uploader" -> if (!negated) uploader = value
                namespace in NAMESPACES -> {
                    val mapped = NAMESPACES.getValue(namespace)
                    if (mapped == "language") hasExplicitLanguage = true
                    if (',' !in value) {
                        tags += "${if (negated) "-" else ""}$mapped:${value.lowercase(Locale.ROOT).replace(' ', '_')}"
                    }
                }
                namespace.isNotEmpty() -> if (!negated) words += "$ns:$value"
                exact -> if (',' !in value) {
                    tags += "${if (negated) "-" else ""}${value.lowercase(Locale.ROOT).replace(' ', '_')}"
                }
                !negated -> words += value
            }
        }

        val title = words.joinToString(" ").trim().ifEmpty { null }
        return ParsedQuery(
            title = title,
            tags = tags.distinct(),
            uploader = uploader,
            hasExplicitLanguage = hasExplicitLanguage,
        )
    }

    data class SearchSpec(
        val title: String?,
        val extraTags: List<String> = emptyList(),
        val uploader: String? = null,
        /** When true on page 1, merge results with the next spec instead of stopping immediately. */
        val mergeNextOnFirstPage: Boolean = false,
    )

    /**
     * Builds ordered search attempts for a user query:
     * 1. Parsed title + E-Hentai tags (and for <= 4 ASCII words, also merges tag-search results on page 1 just like
     *    EhViewer's `PandaChaikaQuery.searches()` so queries like `mind control` or romanized artists find tag hits too).
     * 2. Tag-only search (`words` with spaces turned to underscores).
     * 3. Bracket-stripped core title (`[Circle (Artist)] Title [Chinese]` -> `Title`).
     * 4. Other spelling (`チビゴン` <-> `Chibigon`) as both title and tag.
     * 5. Japanese Shinjitai Kanji conversion (`樱` -> `桜`, `气` -> `気`, `学园` -> `学園`, `姐妹` -> `姉妹`).
     * 6. Censor-mark variants (`催眠` <-> `催●` / `催〇` / `●●`).
     */
    fun buildSearchSpecs(
        rawQuery: String,
        alternativeSpelling: String? = null,
        japaneseKanjiConverter: (String) -> String = ::toJapaneseKanji,
    ): List<SearchSpec> {
        val parsed = parseQuery(rawQuery)
        if (parsed.title == null && parsed.tags.isEmpty() && parsed.uploader == null) {
            return listOf(SearchSpec(title = null))
        }

        val specs = LinkedHashSet<SearchSpec>()
        val title = parsed.title
        val baseTags = parsed.tags
        val uploader = parsed.uploader

        val canSearchAsTag = title != null &&
            ':' !in title &&
            ',' !in title &&
            title.split(Regex("""\s+""")).size <= MAX_TAG_WORDS
        val isAsciiTagCandidate = canSearchAsTag && title.all { it.code < 0x80 }

        specs += SearchSpec(
            title = title,
            extraTags = baseTags,
            uploader = uploader,
            mergeNextOnFirstPage = isAsciiTagCandidate,
        )

        if (canSearchAsTag) {
            val tagForm = title.lowercase(Locale.ROOT).replace(Regex("""\s+"""), "_")
            specs += SearchSpec(title = null, extraTags = (baseTags + tagForm).distinct(), uploader = uploader)
        }

        if (title != null) {
            val core = CrossAppSearch.coreTitle(title).takeIf { it.isNotBlank() && it != title }
            if (core != null) {
                specs += SearchSpec(title = core, extraTags = baseTags, uploader = uploader)
            }

            val targetForVariants = core ?: title
            for (variant in censorVariants(targetForVariants)) {
                specs += SearchSpec(title = variant, extraTags = baseTags, uploader = uploader)
            }

            val jpnKanji = japaneseKanjiConverter(targetForVariants).takeIf {
                it.isNotBlank() && it != targetForVariants
            }
            if (jpnKanji != null) {
                specs += SearchSpec(title = jpnKanji, extraTags = baseTags, uploader = uploader)
                for (variant in censorVariants(jpnKanji)) {
                    specs += SearchSpec(title = variant, extraTags = baseTags, uploader = uploader)
                }
            }
        }

        val alt = alternativeSpelling?.trim()?.takeIf {
            it.isNotEmpty() &&
                !it.equals(rawQuery.trim(), ignoreCase = true)
        }
        if (alt != null) {
            val altCanTag = ':' !in alt && ',' !in alt && alt.split(Regex("""\s+""")).size <= MAX_TAG_WORDS
            val altAscii = altCanTag && alt.all { it.code < 0x80 }
            specs += SearchSpec(
                title = alt,
                extraTags = baseTags,
                uploader = uploader,
                mergeNextOnFirstPage = altAscii,
            )
            if (altCanTag) {
                val altTag = alt.lowercase(Locale.ROOT).replace(Regex("""\s+"""), "_")
                specs += SearchSpec(title = null, extraTags = (baseTags + altTag).distinct(), uploader = uploader)
            }
        }

        return specs.toList()
    }

    /** Censor-mark substitutions common in Japanese doujinshi titles on E-Hentai / PandaChaika. */
    fun censorVariants(text: String): List<String> {
        val out = LinkedHashSet<String>()
        if ("催眠" in text) {
            out += text.replace("催眠", "催●")
            out += text.replace("催眠", "催〇")
            out += text.replace("催眠", "●●")
        }
        if (CENSORED_SAIMIN_REGEX.containsMatchIn(text)) {
            out += text.replace(CENSORED_SAIMIN_REGEX, "催眠")
        }
        out.remove(text)
        return out.toList()
    }

    /** Converts Simplified/Traditional Chinese characters in [text] to Japanese Shinjitai Kanji forms. */
    fun toJapaneseKanji(text: String): String {
        if (text.all { it.code < 0x80 }) return text
        val traditional = icuSimplifiedToTraditional(text)
        return buildString(traditional.length) {
            for (i in traditional.indices) {
                val origChar = text.getOrNull(i)
                val tradChar = traditional[i]
                val mapped = TO_JAPANESE_KANJI[tradChar]
                    ?: (origChar?.let { TO_JAPANESE_KANJI[it] })
                    ?: tradChar
                append(mapped)
            }
        }
    }

    private fun icuSimplifiedToTraditional(text: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return text
        return runCatching {
            Transliterator.getInstance("Simplified-Traditional").transliterate(text)
        }.getOrDefault(text)
    }

    /**
     * Language tags for a PandaChaika sub-source (`lang`).
     * Note: raw Japanese galleries on E-Hentai / PandaChaika rarely carry `language:japanese`, so `lang == "ja"` must
     * NOT require `japanese` (doing so drops ~90% of Japanese works); instead it excludes translated languages.
     */
    fun defaultLanguageTags(lang: String, forSearch: Boolean): List<String> = when (lang) {
        "en" -> listOf("english")
        "zh" -> listOf("chinese")
        "id" -> listOf("indonesian")
        "ja" -> if (forSearch) emptyList() else listOf("-english", "-chinese", "-indonesian")
        else -> emptyList()
    }

    /** Builds a `/search/?...&json=` URL mirroring PandaChaika's own `FilterList` plus [spec]. */
    fun buildSearchUrl(
        baseUrl: String,
        page: Int,
        spec: SearchSpec,
        filters: FilterList,
        languageTags: List<String>,
    ): HttpUrl {
        val tags = ArrayList<String>()
        tags.addAll(languageTags)
        tags.addAll(spec.extraTags)

        var sort: String? = null
        var ascDesc: String? = null
        var category: String? = null
        var reason = ""
        var uploader = spec.uploader.orEmpty()
        var pagesMin = 1
        var pagesMax = 9999

        filters.forEach { filter ->
            when (filter) {
                is Filter.Sort -> {
                    val sel = filter.state
                    if (sel != null) {
                        sort = SORT_VALUES.getOrNull(sel.index) ?: "public_date"
                        ascDesc = if (sel.ascending) "asc" else "desc"
                    }
                }
                is Filter.Select<*> -> {
                    val chosen = filter.values.getOrNull(filter.state)?.toString().orEmpty()
                    category = chosen.replace("All", "")
                }
                is Filter.Text -> {
                    if (filter.name == "Pages") {
                        if (filter.state.isNotBlank()) {
                            val (min, max) = parsePageRange(filter.state)
                            pagesMin = min
                            pagesMax = max
                        }
                    } else {
                        val type = TEXT_FILTER_TYPES[filter.name]
                        if (type != null && filter.state.isNotEmpty()) {
                            when (type) {
                                "reason" -> reason = filter.state
                                "uploader" -> if (uploader.isEmpty()) uploader = filter.state
                                else -> {
                                    filter.state.split(",")
                                        .filter(String::isNotBlank)
                                        .forEach { rawTag ->
                                            val trimmed = rawTag.trim()
                                            tags += buildString {
                                                if (trimmed.startsWith('-')) append('-')
                                                append(type)
                                                if (type.isNotBlank()) append(':')
                                                append(
                                                    trimmed.lowercase(Locale.ROOT).removePrefix("-").replace(' ', '_'),
                                                )
                                            }
                                        }
                                }
                            }
                        }
                    }
                }
                else -> Unit
            }
        }

        val distinctTags = tags.filter { it.isNotBlank() }.distinct()
        return "$baseUrl/search/".toHttpUrl().newBuilder().apply {
            if (sort != null) addQueryParameter("sort", sort)
            if (ascDesc != null) addQueryParameter("asc_desc", ascDesc)
            if (category != null) addQueryParameter("category", category)
            addQueryParameter("title", spec.title.orEmpty())
            addQueryParameter("tags", distinctTags.joinToString(","))
            addQueryParameter("filecount_from", pagesMin.toString())
            addQueryParameter("filecount_to", pagesMax.toString())
            addQueryParameter("reason", reason)
            addQueryParameter("uploader", uploader)
            addQueryParameter("page", page.toString())
            addQueryParameter("apply", "")
            addQueryParameter("json", "")
        }.build()
    }

    fun buildListingUrl(baseUrl: String, page: Int, sort: String, languageTags: List<String>): HttpUrl {
        return "$baseUrl/search/".toHttpUrl().newBuilder().apply {
            addQueryParameter("tags", languageTags.filter { it.isNotBlank() }.joinToString(","))
            addQueryParameter("sort", sort)
            addQueryParameter("apply", "")
            addQueryParameter("json", "")
            addQueryParameter("page", page.toString())
        }.build()
    }

    private fun parsePageRange(query: String, minPages: Int = 1, maxPages: Int = 9999): Pair<Int, Int> {
        val num = query.filter(Char::isDigit).toIntOrNull() ?: -1
        fun limited(n: Int = num): Int = n.coerceIn(minPages, maxPages)
        if (num < 0) return minPages to maxPages
        return when (query.firstOrNull()) {
            '<' -> 1 to if (query.getOrNull(1) == '=') limited() else limited(num + 1)
            '>' -> limited(if (query.getOrNull(1) == '=') num else num + 1) to maxPages
            '=' -> when (query.getOrNull(1)) {
                '>' -> limited() to maxPages
                '<' -> 1 to limited(maxPages)
                else -> limited() to limited()
            }
            else -> limited() to limited()
        }
    }

    @Serializable
    data class ArchiveSearchResponse(
        val archives: List<ArchiveDto> = emptyList(),
        @SerialName("has_next") val hasNext: Boolean = false,
    )

    @Serializable
    data class ArchiveDto(
        val id: Int,
        val title: String = "",
        @SerialName("title_jpn") val titleJpn: String? = null,
        val thumbnail: String = "",
        val posted: Long? = null,
        @SerialName("public_date") val publicDate: Long? = null,
        val filecount: Int = 0,
        val filesize: Double = 0.0,
        val tags: List<String> = emptyList(),
        val uploader: String? = null,
    ) {
        fun toSManga(baseUrl: String, fallbackJapaneseTitle: ((String, List<String>) -> String?)? = null): SManga {
            val groups = filterTags("group", tags = tags)
            val artists = filterTags("artist", tags = tags)
            val publishers = filterTags("publisher", tags = tags)
            val characters = filterTags("character", tags = tags)
            val male = filterTagList("male", tags = tags)
            val female = filterTagList("female", tags = tags)
            val others = filterTagList(
                exclude = listOf("female", "male", "artist", "publisher", "group", "parody"),
                tags = tags,
            )
            val parodies = filterTags("parody", tags = tags)

            val rawJpn = titleJpn?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackJapaneseTitle?.invoke(title, listOfNotNull(artists, groups))
            val displayTitle = rawJpn ?: title

            return SManga.create().apply {
                url = id.toString()
                this.title = displayTitle
                thumbnail_url = when {
                    thumbnail.isBlank() -> null
                    thumbnail.startsWith("http") -> thumbnail
                    thumbnail.startsWith("/") -> baseUrl.trimEnd('/') + thumbnail
                    else -> "$baseUrl/$thumbnail"
                }
                author = groups ?: artists
                artist = artists
                genre = (male + female + others).joinToString()
                description = buildString {
                    append("Uploader: ", uploader?.ifEmpty { null } ?: "Anonymous", "\n")
                    if (publishers != null) append("Publishers: ", publishers, "\n")
                    append("\n")

                    var hasMeta = false
                    if (parodies != null) {
                        append("Parodies: ", parodies, "\n")
                        hasMeta = true
                    }
                    if (characters != null) {
                        append("Characters: ", characters, "\n")
                        hasMeta = true
                    }
                    if (hasMeta) append("\n")

                    if (male.isNotEmpty()) append("Male tags: ", male.joinToString(), "\n\n")
                    if (female.isNotEmpty()) append("Female tags: ", female.joinToString(), "\n\n")
                    if (others.isNotEmpty()) append("Other tags: ", others.joinToString(), "\n\n")

                    if (rawJpn != null && rawJpn != title && title.isNotBlank()) {
                        append("Romanized Title: ", title, "\n")
                    }
                    if (rawJpn != null) {
                        append("Japanese Title: ", rawJpn, "\n")
                    }
                    append("Pages: ", filecount, "\n")
                    append("File Size: ", readableSize(filesize), "\n")
                    if (publicDate != null) {
                        append(
                            "Public Date: ",
                            dateFormatter.format(Instant.ofEpochSecond(publicDate).atZone(ZoneId.systemDefault())),
                            "\n",
                        )
                    }
                    if (posted != null) {
                        append(
                            "Posted: ",
                            dateFormatter.format(Instant.ofEpochSecond(posted).atZone(ZoneId.systemDefault())),
                            "\n",
                        )
                    }
                }
                status = SManga.COMPLETED
                update_strategy = UpdateStrategy.ONLY_FETCH_ONCE
                initialized = true
            }
        }
    }

    fun decodeSearchResponse(body: String): ArchiveSearchResponse =
        json.decodeFromString(ArchiveSearchResponse.serializer(), body)

    private fun filterTagList(
        include: String = "",
        exclude: List<String> = emptyList(),
        tags: List<String>,
    ): List<String> = tags
        .filter { tag ->
            (include.isEmpty() || tag.startsWith("$include:")) &&
                exclude.none { ex -> tag.startsWith("$ex:") }
        }
        .map { tag ->
            tag.substringAfter(":").replace("_", " ").split(" ").joinToString(" ") { word ->
                word.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.getDefault()) else ch.toString()
                }
            }
        }

    private fun filterTags(
        include: String = "",
        exclude: List<String> = emptyList(),
        tags: List<String>,
    ): String? = filterTagList(include, exclude, tags).joinToString().takeIf { it.isNotBlank() }

    private fun readableSize(bytes: Double): String = when {
        bytes >= 300.0 * 1000 * 1000 -> "${"%.2f".format(Locale.US, bytes / (1000.0 * 1000.0 * 1000.0))} GB"
        bytes >= 100.0 * 1000 -> "${"%.2f".format(Locale.US, bytes / (1000.0 * 1000.0))} MB"
        bytes >= 1000.0 -> "${"%.2f".format(Locale.US, bytes / 1000.0)} kB"
        else -> "${bytes.toLong()} B"
    }
}
