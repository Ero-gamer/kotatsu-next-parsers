package org.koitharu.kotatsu.parsers.site.ar

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import java.io.IOException
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * ProComic (procomic.pro, mirror procomic.net): JSON API under `/api/public/`.
 *
 * - Listing needs a Cloudflare Turnstile token (`x-turnstile-token`) after the first requests. It is minted in the
 *   site's series page with [evaluateJs] (main world, no WebMessageListener / script worlds, so it runs on old WebViews).
 * - The reader only hands out its pages to a browser, so [getPages] opens the chapter and scrolls through the
 *   reader slots (see [PAGES_SCRIPT]). Pages the reader lays out in pieces are stitched in [intercept].
 *
 * [Manga.url] is `type/id/slug`, [MangaChapter.url] is the reader path `/ar/chapter/slug-number-id`.
 */
@MangaSourceParser("PROCOMIC", "ProComic", "ar")
internal class Procomic(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.PROCOMIC, pageSize = 12) {

	override val configKeyDomain = ConfigKey.Domain("procomic.pro", "procomic.net")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RATING, // "total_popularity"
		SortOrder.ADDED_ASC, // "oldest"
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearSupported = true,
		)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.build()

	// Sensitive series render the reader only with the site's safe browsing switched off. Goes through the cookie jar
	// (not a Cookie header, which would replace cf_clearance).
	private fun ensureCookies() {
		configKeyDomain.presetValues.forEach { context.cookieJar.insertCookies(it, "safe_browsing=off") }
	}

	private val mirrorDomain get() = configKeyDomain.presetValues.firstOrNull { it != domain } ?: domain
	private val seriesUrl get() = "https://$domain/ar/series"

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = loadGenres().map { MangaTag(title = it.second, key = it.first, source = source) }.toSet()
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHUA, ContentType.MANHWA),
		)
	}

	/** English name (the API's key) to Arabic name. */
	private suspend fun loadGenres(): List<Pair<String, String>> = runCatching {
		webClient.httpGet("https://$domain/api/categories/series/genres".toHttpUrl(), apiHeaders()).parseJsonArray()
			.let { array ->
				(0 until array.length()).mapNotNull { i ->
					val item = array.optJSONObject(i) ?: return@mapNotNull null
					val en = item.getStringOrNull("en") ?: return@mapNotNull null
					en to (item.getStringOrNull("ar") ?: en)
				}
			}
	}.getOrDefault(emptyList())

	// ---------------------------------------------------------------- listing

	// The app's page number and the API's drift apart: API pages with nothing readable are skipped.
	private val cursors = ConcurrentHashMap<String, Int>()
	private val throttleMutex = Mutex()
	private var lastListRequest = 0L

	@Volatile private var listToken: String? = null
	@Volatile private var listTokenAt = 0L
	private val tokenMutex = Mutex()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		ensureCookies()
		val signature = "$order|$filter"
		val include = filter.tags.map { it.key }
		val exclude = filter.tagsExclude.map { it.key }
		// Genres are matched here, so take the API's largest pages.
		val limit = if (include.isEmpty() && exclude.isEmpty()) LIST_LIMIT else GENRE_LIST_LIMIT
		val saved = if (page <= 1) null else cursors["$signature#$page"]
		// The previous page was the last one: do not restart from API page 1 (an unvisited offset has no cursor).
		if (saved == END_OF_RESULTS) return emptyList()
		var apiPage = saved ?: 1
		val types = filter.types.mapNotNull {
			when (it) {
				ContentType.MANGA -> "manga"
				ContentType.MANHUA -> "manhua"
				ContentType.MANHWA -> "manhwa"
				else -> null
			}
		}.toSet()
		val selectedStates = filter.states.filter {
			it == MangaState.ONGOING || it == MangaState.FINISHED || it == MangaState.PAUSED
		}.toSet()

		while (true) {
			val url = "https://$domain/api/public/content".toHttpUrl().newBuilder().apply {
				filter.query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("search", it.trim()) }
				addQueryParameter(
					"sort",
					when (order) {
						SortOrder.POPULARITY -> "popular"
						SortOrder.UPDATED -> "latest_chapter"
						SortOrder.NEWEST -> "latest"
						SortOrder.RATING -> "total_popularity"
						SortOrder.ADDED_ASC -> "oldest"
						SortOrder.ALPHABETICAL -> "az"
						SortOrder.ALPHABETICAL_DESC -> "za"
						else -> "popular"
					},
				)
				// The API takes one value: with several selected it is not asked, the rest is matched below.
				if (types.size == 1) addQueryParameter("type", types.first())
				if (selectedStates.size == 1) {
					addQueryParameter(
						"progress",
						when (selectedStates.first()) {
							MangaState.ONGOING -> "مستمر"
							MangaState.FINISHED -> "مكتمل"
							else -> "متوقف"
						},
					)
				}
				if (filter.year != YEAR_UNKNOWN) addQueryParameter("year", filter.year.toString())
				addQueryParameter("limit", limit.toString())
				addQueryParameter("page", apiPage.toString())
			}.build()

			val json = listingRequest(url)
			val meta = json.getJSONObject("meta")
			val hasNext = meta.getInt("page") < meta.getInt("pages")
			apiPage++
			val mangas = json.getJSONArray("data").mapJSON { it }
				.filter { it.isReadable() && it.matchesGenres(include, exclude) && it.matchesTypeAndState(types, selectedStates) }
				.map { it.toManga() }
			cursors["$signature#${page + 1}"] = if (hasNext) apiPage else END_OF_RESULTS
			if (mangas.isNotEmpty() || !hasNext) return mangas
		}
	}

	private fun JSONObject.isReadable() = optString("type") != "novel" && !optBoolean("isBlockedSeries", false)

	private fun JSONObject.matchesTypeAndState(types: Set<String>, states: Set<MangaState>): Boolean {
		if (types.size > 1 && optString("type") !in types) return false
		// Same classification as the mapping, so every spelling of "paused" counts.
		if (states.size > 1 && parseState(getStringOrNull("progress")) !in states) return false
		return true
	}

	private fun JSONObject.matchesGenres(include: List<String>, exclude: List<String>): Boolean {
		if (include.isEmpty() && exclude.isEmpty()) return true
		val genres = optJSONObject("metadata")?.optJSONArray("genres")?.toStringList().orEmpty()
		return genres.containsAll(include) && genres.none { it in exclude }
	}

	private suspend fun listingRequest(url: HttpUrl): JSONObject {
		throttleList()
		val token = listToken?.takeIf { System.currentTimeMillis() - listTokenAt < TOKEN_TTL }
		return try {
			webClient.httpGet(url, listHeaders(token)).parseJson()
		} catch (e: HttpStatusException) {
			if (e.statusCode != 403) throw e
			// Get the token first: waiting for it must not use up this request's slot.
			val fresh = newToken(token)
			throttleList()
			webClient.httpGet(url, listHeaders(fresh)).parseJson()
		}
	}

	// The listing API 403s requests closer than about 5 s apart.
	private suspend fun throttleList() = throttleMutex.withLock {
		val wait = lastListRequest + LIST_INTERVAL - System.currentTimeMillis()
		if (wait > 0) delay(wait)
		lastListRequest = System.currentTimeMillis()
	}

	private fun listHeaders(token: String?): Headers = apiHeaders().newBuilder().apply {
		set("Referer", seriesUrl)
		if (token != null) set("x-turnstile-token", token)
	}.build()

	private fun apiHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/json, text/plain, */*")
		.build()

	// Reuses a token another request minted meanwhile.
	private suspend fun newToken(stale: String?): String = tokenMutex.withLock {
		listToken?.takeIf { it != stale && System.currentTimeMillis() - listTokenAt < TOKEN_TTL }
			?: mintToken().also {
				listToken = it
				listTokenAt = System.currentTimeMillis()
			}
	}

	private suspend fun mintToken(): String {
		val raw = context.evaluateJs(seriesUrl, TOKEN_SCRIPT, 60_000L)
			?: throw ParseException("Turnstile token was not issued in time", seriesUrl)
		val value = raw.decodeWebViewValue()
		return when {
			value == "interactive" -> context.requestBrowserAction(this, seriesUrl)
			value.startsWith("error:") -> throw ParseException("Turnstile failed (${value.removePrefix("error:")})", seriesUrl)
			else -> value
		}
	}

	// ---------------------------------------------------------------- manga

	private fun JSONObject.toManga(): Manga {
		val id = getInt("id")
		val slug = getString("slug")
		val type = getString("type")
		val meta = optJSONObject("metadata")
		val url = "$type/$id/$slug"
		return Manga(
			id = generateUid(url),
			title = getString("title"),
			altTitles = emptySet(),
			url = url,
			publicUrl = "https://$domain/ar/$slug-$id",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = coverUrl(meta),
			tags = meta?.optJSONArray("genres")?.toStringList().orEmpty()
				.map { MangaTag(title = it, key = it, source = source) }.toSet(),
			state = parseState(getStringOrNull("progress")),
			authors = emptySet(),
			source = source,
		)
	}

	private fun JSONObject.coverUrl(meta: JSONObject?): String? {
		val cover = getStringOrNull("coverImage") ?: meta?.getStringOrNull("coverImage") ?: getStringOrNull("thumbnail")
		?: return null
		if (!cover.startsWith("/")) return cover
		val cdn = getStringOrNull("cdn_path") ?: return "https://$domain$cover"
		return "https://$cdn.$domain$cover"
	}

	private fun parseState(progress: String?) = when (progress?.trim()) {
		"مستمر" -> MangaState.ONGOING
		"مكتمل" -> MangaState.FINISHED
		"متوقف", "متوقف من الراو" -> MangaState.PAUSED
		else -> null
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		ensureCookies()
		val (type, id, slug) = manga.url.split('/').let { Triple(it[0], it[1], it[2]) }
		val chaptersDeferred = async { fetchChapters(type, id, slug) }
		val genreTitles = runCatching { loadGenres().toMap() }.getOrDefault(emptyMap())
		val json = apiGet("https://$domain/api/public/content/$id")
		// Keep the identity the caller passed in (the API's slug may differ from the saved one).
		detailsOf(json, genreTitles).copy(id = manga.id, url = manga.url, chapters = chaptersDeferred.await())
	}

	private fun detailsOf(json: JSONObject, genreTitles: Map<String, String>): Manga {
		val base = json.toManga()
		val meta = json.optJSONObject("metadata")
		val altTitles = (listOfNotNull(meta?.getStringOrNull("originalTitle")) +
			meta?.optJSONArray("altTitles")?.toStringList().orEmpty()).toSet()
		val authors = listOfNotNull(meta?.optAuthors("author"), meta?.optAuthors("artist")).flatten().toSet()
		val tags = LinkedHashSet<MangaTag>()
		json.getStringOrNull("type")?.let { tags += MangaTag(it.toTitleCase(), it, source) }
		meta?.getStringOrNull("origin")?.let { tags += MangaTag(it.toTitleCase(), it, source) }
		meta?.getStringOrNull("year")?.let { tags += MangaTag(it, it, source) }
		meta?.optJSONArray("genres")?.toStringList()?.forEach {
			tags += MangaTag(genreTitles[it] ?: it, it, source)
		}
		meta?.optJSONArray("tags")?.toStringList()?.forEach { tags += MangaTag(it, it, source) }
		return base.copy(
			altTitles = altTitles,
			authors = authors,
			tags = tags,
			description = json.getStringOrNull("description"),
		)
	}

	// An author is a string or a list of strings.
	private fun JSONObject.optAuthors(key: String): List<String> = when (val value = opt(key)) {
		is JSONArray -> value.toStringList()
		is String -> listOf(value)
		else -> emptyList()
	}.filter { it.isNotBlank() }

	private suspend fun fetchChapters(type: String, id: String, slug: String): List<MangaChapter> {
		val base = "https://$domain/api/public/$type/$id/chapters?limit=$CHAPTER_LIMIT&order=asc&page="
		val first = apiGet(base + 1)
		val total = first.optInt("total")
		val pages = (total + CHAPTER_LIMIT - 1) / CHAPTER_LIMIT
		val rest = coroutineScope {
			(2..pages).map { page -> async { apiGet(base + page) } }.awaitAll()
		}
		return (listOf(first) + rest).asSequence()
			.flatMap { it.getJSONArray("data").mapJSON { item -> item }.asSequence() }
			.filter { it.optString("language") == "AR" }
			.filterNot {
				it.optBoolean("lockedForever") || it.optBoolean("lockedByCoins") ||
					it.optBoolean("lockedByShortlink") || it.optBoolean("lockedByExclusive")
			}
			.map { item ->
				val chapterId = item.getInt("id")
				val number = item.getString("chapter_number")
				val title = item.getStringOrNull("title")?.takeIf { it.isNotBlank() && it != number }
				val url = "/ar/chapter/$slug-$number-$chapterId"
				MangaChapter(
					id = generateUid(url),
					title = title,
					number = number.toFloatOrNull() ?: 0f,
					volume = 0,
					url = url,
					scanlator = item.getStringOrNull("translator"),
					uploadDate = item.getStringOrNull("published_at")?.let {
						runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
					} ?: 0L,
					branch = null,
					source = source,
				)
			}
			.toList()
	}

	/** API GET; the site often stalls just before the end of a response, so ask again. */
	private suspend fun apiGet(url: String): JSONObject {
		var attempt = 1
		while (true) {
			try {
				return webClient.httpGet(url.toHttpUrl(), apiHeaders()).parseJson()
			} catch (e: IOException) {
				if (attempt++ >= API_ATTEMPTS) throw e
			}
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val host = link.host.removePrefix("www.")
		if (host !in configKeyDomain.presetValues) return null
		val segments = link.pathSegments.filter { it.isNotEmpty() && it != "ar" && it != "en" }
		val id = segments.lastOrNull()?.substringAfterLast('-')?.toIntOrNull() ?: return null
		val seriesId = if (segments.first() == "chapter") {
			runCatching { apiGet("https://$host/api/public/chapters/$id").getInt("content_id") }.getOrNull()
				?: return null
		} else {
			id
		}
		val json = runCatching { apiGet("https://$host/api/public/content/$seriesId") }.getOrNull() ?: return null
		if (!json.isReadable()) return null
		return detailsOf(json, emptyMap())
	}

	// ---------------------------------------------------------------- pages

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		ensureCookies()
		val hosts = listOf(domain, mirrorDomain).distinct()
		// One line per host, so the error says what each of them did instead of only the last one.
		val failures = ArrayList<String>(hosts.size)
		var checkUrl: String? = null
		for (host in hosts) {
			val readerUrl = chapter.url.toAbsoluteUrl(host)
			val raw = context.evaluateJs(readerUrl, PAGES_SCRIPT, PAGES_TIMEOUT)
			if (raw == null) {
				failures += "$host: no answer in ${PAGES_TIMEOUT / 1000}s ($readerUrl)"
				continue
			}
			val answer = JSONObject(raw.decodeWebViewValue())
			when {
				answer.optBoolean("wrong") -> {
					// The site sent the chapter off the chapter route, try the other host.
					failures += "$host: left the chapter route (${answer.optString("at")}) ${answer.optString("d")}"
					continue
				}
				answer.optBoolean("check") -> {
					// Another host may still open the chapter; the browser check is asked for when none did.
					if (checkUrl == null) checkUrl = readerUrl
					failures += "$host: security check ${answer.optString("d")}"
					continue
				}
				answer.has("error") -> {
					failures += "$host: ${answer.optString("error")} (${answer.optString("at")}) ${answer.optString("d")}"
					continue
				}
			}
			return parsePages(chapter, answer.getJSONArray("pages"))
		}
		checkUrl?.let { context.requestBrowserAction(this, it) }
		val reason = failures.joinToString("; ").ifEmpty { "No pages found" }
		throw ParseException("The site did not open the chapter ($reason)", checkUrl ?: chapter.url.toAbsoluteUrl(domain))
	}

	private fun parsePages(chapter: MangaChapter, pages: JSONArray): List<MangaPage> =
		pages.mapJSON { it }.mapIndexed { index, page ->
			val url = if (page.has("pieces")) {
				val pieces = page.getJSONArray("pieces")
				pieces.getJSONObject(0).getString("url").toHttpUrl().newBuilder()
					.fragment(PIECES_PREFIX + pieces.toString())
					.build().toString()
			} else {
				page.getString("url")
			}
			MangaPage(
				id = generateUid("${chapter.url}/$index"),
				url = url,
				preview = null,
				source = source,
			)
		}

	override fun intercept(chain: Interceptor.Chain): Response {
		val original = chain.request()
		val request = if (original.url.host.endsWith(IMAGE_DOMAIN) && original.header("Referer") == null) {
			original.newBuilder().header("Referer", "https://$domain/").build()
		} else {
			original
		}
		val fragment = request.url.fragment?.takeIf { it.startsWith(PIECES_PREFIX) }
			?: return chain.proceed(request)
		val pieces = JSONArray(fragment.removePrefix(PIECES_PREFIX)).mapJSON { it }
		val first = chain.proceed(request.newBuilder().url(request.url.newBuilder().fragment(null).build()).build())
		if (!first.isSuccessful) return first
		// The first piece is the response; every piece is drawn onto the page from its own response.
		return context.redrawImageResponse(first) { firstBitmap ->
			val head = pieces.first()
			val page = context.createBitmap(
				(firstBitmap.width / head.getDouble("width")).roundToInt(),
				(firstBitmap.height / head.getDouble("height")).roundToInt(),
			)
			fun draw(piece: JSONObject, bitmap: org.koitharu.kotatsu.parsers.bitmap.Bitmap) {
				page.drawBitmap(
					bitmap,
					Rect(0, 0, bitmap.width, bitmap.height),
					Rect(
						(piece.getDouble("left") * page.width).roundToInt(),
						(piece.getDouble("top") * page.height).roundToInt(),
						((piece.getDouble("left") + piece.getDouble("width")) * page.width).roundToInt(),
						((piece.getDouble("top") + piece.getDouble("height")) * page.height).roundToInt(),
					),
				)
			}
			draw(head, firstBitmap)
			for (piece in pieces.drop(1)) {
				val pieceUrl = piece.getString("url").toHttpUrl()
				val response = chain.proceed(request.newBuilder().url(pieceUrl).build())
				if (!response.isSuccessful) {
					response.close()
					throw IOException("Piece failed: HTTP ${response.code}")
				}
				// Decoding is only available through redrawImageResponse; the 1x1 result is discarded.
				context.redrawImageResponse(response) { bitmap ->
					draw(piece, bitmap)
					context.createBitmap(1, 1)
				}.close()
			}
			page
		}
	}

	private fun String.decodeWebViewValue(): String =
		runCatching { JSONTokener(this).nextValue() as? String }.getOrNull() ?: this

	private fun JSONArray.toStringList(): List<String> = (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }

	private companion object {
		const val LIST_LIMIT = 12
		const val GENRE_LIST_LIMIT = 50
		const val CHAPTER_LIMIT = 100
		const val END_OF_RESULTS = -1
		const val API_ATTEMPTS = 3
		const val LIST_INTERVAL = 5_000L
		const val TOKEN_TTL = 4 * 60_000L
		const val PAGES_TIMEOUT = 60_000L
		const val IMAGE_DOMAIN = ".procomic.im"
		const val PIECES_PREFIX = "pcpieces="
		const val TURNSTILE_SITE_KEY = "0x4AAAAAACk1d7qWJi_of2qU"

		// Polled by the app until it returns something. Runs in the page's own world (no isolated script world).
		val TOKEN_SCRIPT = """
			(() => {
				const input = document.querySelector('input[name="cf-turnstile-response"]');
				if (input && input.value) return input.value;
				const s = window.__pcTs || (window.__pcTs = {});
				if (s.token) return s.token;
				if (s.interactive) return 'interactive';
				if (s.error) return 'error:' + s.error;
				if (!s.started) {
					s.started = true;
					const render = () => {
						const box = document.createElement('div');
						document.body.appendChild(box);
						window.turnstile.render(box, {
							sitekey: '$TURNSTILE_SITE_KEY',
							appearance: 'interaction-only',
							callback: (t) => { s.token = t; },
							'before-interactive-callback': () => { s.interactive = true; },
							'error-callback': (e) => { s.error = String(e || 'unknown'); },
						});
					};
					if (window.turnstile) render();
					else {
						const sc = document.createElement('script');
						sc.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
						sc.onload = render;
						sc.onerror = () => { s.error = 'script_load_failed'; };
						document.head.appendChild(sc);
					}
				}
				return null;
			})()
		""".trimIndent()

		// Port of the extension's slot.js, scanning every slot of the reader per call and keeping state on window.
		// Result: {origin, pages: [{url} | {pieces: [{url,left,top,width,height}]}]}, {check:true} when the reader waits
		// on a security check that needs the user, {wrong:true} when the site left the chapter route, {error:..}.
		val PAGES_SCRIPT = """
			(() => {
				// The first poll of this chapter, kept across the reloads below so the give-up time counts from it.
				let since = Date.now();
				try {
					const k = 'pcStart:' + location.pathname;
					// "first:last" poll times. Only a poll that follows within 20 s (a reload) continues an attempt;
					// a later visit to the same chapter starts a new one.
					const [first, last] = (sessionStorage.getItem(k) || '0:0').split(':').map(Number);
					if (first && Date.now() - last < 20000) since = first;
					else sessionStorage.removeItem('pcReloads:' + location.pathname); // a new attempt gets its own reload
					sessionStorage.setItem(k, since + ':' + Date.now());
				} catch (e) {}
				const st = window.__pcReader || (window.__pcReader = { since: since, done: {} });
				// What the page looked like, attached to every failure so the app log says why.
				const diag = () => {
					try {
						const media = performance.getEntriesByType('resource').filter((e) => e.name.includes('/chapter-deferred-media/'));
						const row = document.querySelector('[data-reader-image-row]');
						const list = row && row.parentElement;
						const note = list && [...list.children].find((c) => !c.querySelector('img') && c.textContent.trim());
						return JSON.stringify({
							url: location.href,
							title: document.title.slice(0, 80),
							ready: document.readyState,
							ageMs: Date.now() - st.since,
							resources: performance.getEntriesByType('resource').length,
							media: media.slice(0, 3).map((e) => e.responseStatus + '@' + Math.round(e.responseEnd)),
							row: !!row,
							slots: list ? list.children.length : 0,
							doneSlots: Object.keys(st.done).length,
							note: note ? note.textContent.trim().slice(0, 80) : null,
							body: document.body ? document.body.innerText.trim().replace(/\s+/g, ' ').slice(0, 160) : null,
							cookie: /(^|; )safe_browsing=off/.test(document.cookie),
						});
					} catch (e) { return 'diag failed: ' + e; }
				};
				// A failure ends the attempt: forget it, so a retry right after starts a fresh 45 s window.
				const fail = (o) => {
					try { sessionStorage.removeItem('pcStart:' + location.pathname); } catch (e) {}
					return JSON.stringify(o);
				};
				const retry = () => {
					let n = 0;
					// One budget per chapter: sessionStorage is shared by every chapter opened in this tab.
					const key = 'pcReloads:' + location.pathname;
					try { n = +(sessionStorage.getItem(key) || 0); } catch (e) {}
					if (n >= 1) return fail({ error: 'site', at: location.href, d: diag() });
					try { sessionStorage.setItem(key, String(n + 1)); } catch (e) {}
					location.reload();
					return null;
				};
				// The reader needs safe browsing off; the page's own cookie store may not have it yet.
				if (!/(^|; )safe_browsing=off/.test(document.cookie)) {
					let done = false;
					try { done = sessionStorage.getItem('pcCookie') === '1'; sessionStorage.setItem('pcCookie', '1'); } catch (e) { done = true; }
					if (!done) {
						document.cookie = 'safe_browsing=off; path=/; max-age=31536000';
						location.reload();
						return null;
					}
				}
				const age = Date.now() - st.since;
				if (age > 45000) return fail({ error: 'timeout', at: location.href, d: diag() });
				if (/\b5\d\d:/.test(document.title)) return retry();
				if (age > 6000 && !location.pathname.includes('/chapter/')) return fail({ wrong: true, at: location.href, d: diag() });
				const fetched = performance.getEntriesByType('resource')
					.some((e) => e.name.includes('/chapter-deferred-media/') && e.responseEnd > 0);
				const row = document.querySelector('[data-reader-image-row]');
				if (!row) return null;
				const list = row.parentElement;
				const status = [...list.children].find((c) => !c.querySelector('img') && c.textContent.trim());
				if (!fetched) {
					if (age > 30000) return JSON.stringify({ check: true, d: diag() });
					if (status && !status.querySelector('button')) status.scrollIntoView({ block: 'center' });
					return null;
				}
				if (status) return status.querySelector('button') ? retry() : null;
				const count = list.children.length;
				const out = [];
				let firstPending = -1;
				for (let i = 0; i < count; i++) {
					let r = st.done[i];
					if (!r) {
						const slot = list.children[i];
						const images = [...slot.querySelectorAll('img')].filter((im) =>
							!im.hasAttribute('srcset') &&
							/\.procomic\.im\/(i\/|chapters\/|api\/cdn-image\?)/.test(im.src) &&
							(!im.checkVisibility || im.checkVisibility({ visibilityProperty: true, opacityProperty: true })));
						if (!images.length || images.some((im) => !im.complete || !im.naturalWidth)) {
							if (firstPending < 0) firstPending = i;
							continue;
						}
						const pieces = images.filter((im) => im.style.left);
						r = pieces.length
							? { pieces: pieces.map((p) => ({
								url: p.src,
								left: parseFloat(p.style.left) / 100,
								top: parseFloat(p.style.top) / 100,
								width: parseFloat(p.style.width) / 100,
								height: parseFloat(p.style.height) / 100,
							})) }
							: { url: images[0].src };
						st.done[i] = r;
					}
					out.push(r);
				}
				if (firstPending >= 0) {
					list.children[firstPending].scrollIntoView({ block: 'center' });
					return null;
				}
				return JSON.stringify({ origin: location.origin, pages: out });
			})()
		""".trimIndent()
	}
}
