package com.lagradost.quicknovel.providers

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.quicknovel.ErrorLoadingException
import com.lagradost.quicknovel.HeadMainPageResponse
import com.lagradost.quicknovel.LoadResponse
import com.lagradost.quicknovel.MainAPI
import com.lagradost.quicknovel.MainActivity.Companion.app
import com.lagradost.quicknovel.ReleaseStatus
import com.lagradost.quicknovel.SearchResponse
import com.lagradost.quicknovel.fixUrlNull
import com.lagradost.quicknovel.newChapterData
import com.lagradost.quicknovel.newSearchResponse
import com.lagradost.quicknovel.newStreamResponse
import java.net.URLEncoder

class CentralNovelProvider : MainAPI() {
    override val name = "Central Novel"
    override val mainUrl = "https://centralnovel.com"
    override val lang = "pt"
    override val hasMainPage = true

    override val mainCategories = listOf(
        "Todos" to "",
        "Em andamento" to "em andamento",
        "Completo" to "completo",
        "Hiato" to "hiato",
    )

    override val orderBys = listOf(
        "Popular" to "popular",
        "Atualizados" to "update",
        "Recentes" to "latest",
        "Nota" to "rating",
        "A-Z" to "title",
        "Z-A" to "titlereverse",
    )

    override val tags = listOf(
        "Todos" to "",
        "Ação" to "acao",
        "Aventura" to "aventura",
        "Comédia" to "comedia",
        "Cultivo" to "cultivo",
        "Drama" to "drama",
        "Escolar" to "escolar",
        "Fantasia" to "fantasia",
        "Harém" to "harem",
        "Magia" to "magia",
        "Mistério" to "misterio",
        "Monstros" to "monstros",
        "Romance" to "romance",
        "Sistema" to "sistema",
        "Sobrenatural" to "sobrenatural",
    )

    data class AjaxSearchResponse(
        @JsonProperty("series") val series: List<AjaxSeriesGroup>? = null,
    )

    data class AjaxSeriesGroup(
        @JsonProperty("all") val all: List<AjaxSeriesItem>? = null,
    )

    data class AjaxSeriesItem(
        @JsonProperty("post_title") val title: String? = null,
        @JsonProperty("post_link") val link: String? = null,
        @JsonProperty("post_image") val image: String? = null,
    )

    companion object {
        private const val TAG = "CentralNovel"

        private val jsonMapper = jacksonObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

        private val SEARCH_STOPWORDS = setOf(
            "the", "of", "a", "an", "and", "in", "on", "to", "for",
            "o", "os", "as", "de", "do", "da", "dos", "das", "no", "na", "e", "em"
        )

        /**
         * Builds ordered search candidates so WordPress literal search can still
         * match titles like "Lord of Mysteries" when the user types "lord of the mysteries".
         */
        fun buildSearchCandidates(rawQuery: String): List<String> {
            val cleaned = rawQuery.trim().replace(Regex("\\s+"), " ")
            if (cleaned.isEmpty()) return emptyList()

            val candidates = LinkedHashSet<String>()
            candidates.add(cleaned)

            val words = cleaned.split(" ")
            val withoutStopwords = words.filter { it.lowercase() !in SEARCH_STOPWORDS }
            if (withoutStopwords.isNotEmpty()) {
                candidates.add(withoutStopwords.joinToString(" "))
            }

            if (words.size > 1) {
                val longestKeyword = (withoutStopwords.ifEmpty { words })
                    .maxByOrNull { it.length }
                if (!longestKeyword.isNullOrBlank() && longestKeyword.length >= 4) {
                    candidates.add(longestKeyword)
                }
            }

            return candidates.toList()
        }

        /**
         * Upgrades small 60x85 AJAX search thumbnails to crisp cover images.
         */
        fun upgradeCoverUrl(rawUrl: String?): String? {
            if (rawUrl.isNullOrBlank()) return null
            return rawUrl.replace(Regex("resize=\\d+,\\d+"), "resize=370,500")
        }

        /**
         * Safely parses Central Novel's ts_ac_do_search JSON response.
         */
        fun parseAjaxSearchItems(json: String): List<AjaxSeriesItem> {
            if (json.isBlank()) return emptyList()
            return try {
                val parsed = jsonMapper.readValue(json, AjaxSearchResponse::class.java)
                parsed.series.orEmpty().flatMap { it.all.orEmpty() }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun checkRateLimitOrBlock(statusCode: Int, htmlText: String) {
        if (statusCode == 403 || statusCode == 429 || statusCode == 503) {
            throw ErrorLoadingException(
                "Central Novel limitou temporariamente as requisições (HTTP $statusCode). Aguarde alguns minutos e tente novamente."
            )
        }
        val lower = htmlText.lowercase()
        if (lower.contains("cf-browser-verification") || lower.contains("just a moment...") || lower.contains("challenges.cloudflare.com")) {
            throw ErrorLoadingException(
                "Central Novel ativou verificação temporária do Cloudflare. Aguarde alguns minutos e tente novamente."
            )
        }
    }

    override suspend fun loadMainPage(
        page: Int,
        mainCategory: String?,
        orderBy: String?,
        tag: String?
    ): HeadMainPageResponse {
        val status = URLEncoder.encode(mainCategory.orEmpty(), "UTF-8")
        val order = URLEncoder.encode(orderBy ?: "popular", "UTF-8")
        val genreParam = if (!tag.isNullOrBlank()) {
            "&genre%5B%5D=${URLEncoder.encode(tag, "UTF-8")}"
        } else {
            ""
        }
        val url = "$mainUrl/series/?page=$page&status=$status&type=&order=$order$genreParam"
        val response = app.get(url)
        val bodyText = response.text
        checkRateLimitOrBlock(response.code, bodyText)
        val document = response.document

        val items = document.select("div.listupd article.maindet, div.listupd article.bs").mapNotNull { el ->
            val linkEl = el.selectFirst("h2 a, div.mdthumb a, div.bsx a") ?: return@mapNotNull null
            val href = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val title = el.selectFirst("h2 a")?.text()?.trim()
                ?: linkEl.attr("title").trim().ifEmpty { null }
                ?: return@mapNotNull null
            val img = fixUrlNull(
                el.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
                    ?: el.selectFirst("img")?.attr("data-src")?.takeIf { it.isNotBlank() }
            )

            newSearchResponse(title, href, fix = false) {
                posterUrl = img
            }
        }

        return HeadMainPageResponse(url, items)
    }

    private suspend fun fetchAjaxSearch(query: String): List<SearchResponse> {
        val response = app.post(
            url = "$mainUrl/wp-admin/admin-ajax.php",
            data = mapOf(
                "action" to "ts_ac_do_search",
                "ts_ac_query" to query
            ),
            headers = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to "$mainUrl/"
            )
        )
        val bodyText = response.text
        checkRateLimitOrBlock(response.code, bodyText)

        return parseAjaxSearchItems(bodyText).mapNotNull { item ->
            val title = item.title?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val href = fixUrlNull(item.link?.trim()) ?: return@mapNotNull null
            val img = fixUrlNull(upgradeCoverUrl(item.image?.trim()))
            newSearchResponse(title, href, fix = false) {
                posterUrl = img
            }
        }
    }

    private suspend fun fetchHtmlSearch(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/?s=$encoded"
        val response = app.get(url)
        val bodyText = response.text
        checkRateLimitOrBlock(response.code, bodyText)
        val document = response.document

        return document.select("div.listupd article.maindet, div.listupd article.bs").mapNotNull { el ->
            val linkEl = el.selectFirst("h2 a, div.mdthumb a, div.bsx a") ?: return@mapNotNull null
            val href = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null

            val title = el.selectFirst("h2 a")?.text()?.trim()
                ?: linkEl.attr("title").trim().ifEmpty { null }
                ?: return@mapNotNull null
            val img = fixUrlNull(
                el.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
                    ?: el.selectFirst("img")?.attr("data-src")?.takeIf { it.isNotBlank() }
            )

            newSearchResponse(title, href, fix = false) {
                posterUrl = img
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val candidates = buildSearchCandidates(query)
        var lastError: Throwable? = null

        for (candidate in candidates) {
            val ajaxResults = try {
                fetchAjaxSearch(candidate).distinctBy { it.url }
            } catch (e: ErrorLoadingException) {
                lastError = e
                Log.w(TAG, "AJAX search rate-limited/blocked for '$candidate': ${e.message}")
                throw e
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "AJAX search failed for '$candidate': ${t.message}")
                emptyList()
            }
            if (ajaxResults.isNotEmpty()) {
                Log.d(TAG, "search('$candidate') -> ajax=${ajaxResults.size}")
                return ajaxResults
            }

            val htmlResults = try {
                fetchHtmlSearch(candidate).distinctBy { it.url }
            } catch (e: ErrorLoadingException) {
                lastError = e
                throw e
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "HTML search failed for '$candidate': ${t.message}")
                emptyList()
            }
            if (htmlResults.isNotEmpty()) {
                Log.d(TAG, "search('$candidate') -> html=${htmlResults.size}")
                return htmlResults
            }
        }

        if (lastError is ErrorLoadingException) throw lastError
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val response = app.get(url)
        val bodyText = response.text
        checkRateLimitOrBlock(response.code, bodyText)
        val document = response.document

        val title = document.selectFirst("h1.entry-title")?.text()?.trim()
            ?: throw ErrorLoadingException("Could not find novel title")

        val poster = fixUrlNull(
            document.selectFirst("div.thumb img")?.attr("src")?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("div.thumb img")?.attr("data-src")?.takeIf { it.isNotBlank() }
        )

        val synopsisText = document.selectFirst("[itemprop=description]")?.select("p")
            ?.joinToString("\n\n") { it.text().trim() }
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("[itemprop=description]")?.text()?.trim()

        var authorName: String? = null
        var releaseStatus: ReleaseStatus? = null
        for (span in document.select("div.spe span")) {
            val label = span.selectFirst("b")?.text()?.lowercase()?.trim().orEmpty()
            val value = span.text().substringAfter(":").trim()
            when {
                label.startsWith("autor") -> authorName = value.ifBlank { null }
                label.startsWith("status") -> {
                    releaseStatus = when (value.lowercase()) {
                        "em andamento", "ongoing" -> ReleaseStatus.Ongoing
                        "completo", "completed", "finalizado" -> ReleaseStatus.Completed
                        "hiato", "hiatus", "pausado" -> ReleaseStatus.Paused
                        "dropado", "dropped", "cancelado" -> ReleaseStatus.Dropped
                        else -> null
                    }
                }
            }
        }

        val genreTags = document.select("div.genxed a").mapNotNull {
            it.text().trim().takeIf { t -> t.isNotBlank() }
        }.ifEmpty { null }

        val ratingValue = document.selectFirst("[itemprop=ratingValue]")
            ?.attr("content")
            ?.replace(",", ".")
            ?.toFloatOrNull()
            ?.let { (it * 100).toInt() }

        val chapters = document.select("div.eplister ul li").mapNotNull { li ->
            val linkEl = li.selectFirst("a[href]") ?: return@mapNotNull null
            val chUrl = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val num = linkEl.selectFirst("div.epl-num")?.text()?.trim().orEmpty()
            val chTitle = linkEl.selectFirst("div.epl-title")?.text()?.trim().orEmpty()
            val chDate = linkEl.selectFirst("div.epl-date")?.text()?.trim().orEmpty()

            val fullName = when {
                num.isNotBlank() && chTitle.isNotBlank() -> "$num - $chTitle"
                num.isNotBlank() -> num
                chTitle.isNotBlank() -> chTitle
                else -> return@mapNotNull null
            }

            newChapterData(fullName, chUrl, fix = false) {
                dateOfRelease = chDate.ifBlank { null }
            }
        }.reversed()

        return newStreamResponse(title, url, chapters, fix = false) {
            author = authorName
            posterUrl = poster
            synopsis = synopsisText
            tags = genreTags
            status = releaseStatus
            rating = ratingValue
        }
    }

    override suspend fun loadHtml(url: String): String? {
        val response = app.get(url)
        if (response.code == 403 || response.code == 429 || response.code == 503) {
            return null
        }
        val document = response.document
        val content = document.selectFirst("div.epcontent.entry-content")
            ?: document.selectFirst("div.epcontent")
            ?: return null

        content.select("script, style, iframe, ins, .adsbygoogle, .code-block, .ai-viewport-1, .ai-viewport-2, .ai-viewport-3").remove()
        return content.html().ifBlank { null }
    }
}
