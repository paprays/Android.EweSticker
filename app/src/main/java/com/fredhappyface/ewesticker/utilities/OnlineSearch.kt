package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One meme website. [url] contains `{q}` for the keyword; image addresses are read from every
 * `attr="..."` (HTML) or `"attr":"..."` (JSON) in the response.
 */
data class OnlineSource(val name: String, val url: String, val attr: String, val enabled: Boolean = true)

/**
 * Search memes on user-configurable websites and download the hits so the normal sticker path can send them.
 * shortcut: scrapes HTML/JSON by attribute name; a site that renders results with JavaScript cannot be added.
 */
object OnlineSearch {
	private const val MAX_PER_SOURCE = 24
	private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
	private const val PREF_KEY = "onlineSources"

	val DEFAULT_SOURCES = listOf(
		OnlineSource("斗图啦", "https://www.doutula.com/search?keyword={q}", "data-backup"),
		OnlineSource("发表情", "https://www.fabiaoqing.com/search/bqb/keyword/{q}/type/bq/page/1.html", "data-original", false),
	)

	fun loadSources(prefs: SharedPreferences): List<OnlineSource> {
		val json = prefs.getString(PREF_KEY, null) ?: return DEFAULT_SOURCES
		val arr = JSONArray(json)
		return (0 until arr.length()).map { i ->
			arr.getJSONObject(i).run {
				OnlineSource(getString("name"), getString("url"), getString("attr"), optBoolean("enabled", true))
			}
		}
	}

	fun saveSources(prefs: SharedPreferences, sources: List<OnlineSource>) {
		val arr = JSONArray()
		sources.forEach {
			arr.put(JSONObject().put("name", it.name).put("url", it.url).put("attr", it.attr).put("enabled", it.enabled))
		}
		prefs.edit().putString(PREF_KEY, arr.toString()).apply()
	}

	fun parseImageUrls(text: String, attr: String): List<String> {
		val a = Regex.escape(attr)
		val re = Regex("""(?:\b$a\s*=\s*["']|"$a"\s*:\s*")(https?:[^"'\s<>]+)""")
		return re.findAll(text).map { it.groupValues[1].replace("\\/", "/") }.distinct().take(MAX_PER_SOURCE).toList()
	}

	/** Image type from the first bytes; null when the download is not an image (e.g. an error page). */
	fun detectExt(head: ByteArray): String? = when {
		head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "GIF8" -> "gif"
		head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> "jpg"
		head.size >= 4 && head[0] == 0x89.toByte() && String(head, 1, 3, Charsets.ISO_8859_1) == "PNG" -> "png"
		head.size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
			String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
		else -> null
	}

	fun pageUrl(source: OnlineSource, query: String) = source.url.replace("{q}", URLEncoder.encode(query, "UTF-8"))

	/** Image addresses on one source: by attribute name, or from the rendered page when the name is blank. */
	suspend fun searchUrls(context: Context, source: OnlineSource, query: String): List<String> {
		val page = pageUrl(source, query)
		if (source.attr.isBlank()) return WebPageImages.fetch(context, page)
		return withContext(Dispatchers.IO) {
			parseImageUrls(get(page, null).use { it.readBytes().toString(Charsets.UTF_8) }, source.attr)
		}
	}

	/** Searches every source at once, then downloads the hits into [dir], in source order. */
	suspend fun search(context: Context, query: String, sources: List<OnlineSource>, dir: File): List<File> = coroutineScope {
		val results = sources.map { s ->
			async { runCatching { searchUrls(context, s, query).map { it to origin(s.url) } } }
		}.awaitAll()
		if (results.isNotEmpty() && results.all { it.isFailure }) {
			throw IOException("All sources failed", results.first().exceptionOrNull())
		}
		val hits = results.flatMap { it.getOrDefault(emptyList()) }
		withContext(Dispatchers.IO) {
			dir.mkdirs()
			val now = System.currentTimeMillis()
			dir.listFiles()?.filter { now - it.lastModified() > MAX_AGE_MS }?.forEach { it.delete() }
			val pool = Executors.newFixedThreadPool(6)
			val jobs = hits.map { (url, referer) -> pool.submit<File?> { download(url, referer, dir) } }
			pool.shutdown()
			pool.awaitTermination(30, TimeUnit.SECONDS)
			jobs.mapNotNull { if (it.isDone) runCatching { it.get() }.getOrNull() else null }
		}
	}

	private fun download(url: String, referer: String, dir: File): File? {
		val base = "%08x".format(url.hashCode())
		listOf("gif", "jpg", "png", "webp").map { File(dir, "$base.$it") }.firstOrNull { it.exists() }?.let { return it }
		val tmp = File(dir, "$base.part")
		try {
			get(url, referer).use { input -> tmp.outputStream().use { input.copyTo(it) } }
			if (tmp.length() < 1024) return null // placeholders, spacers, icons
			val head = ByteArray(12)
			val n = tmp.inputStream().use { it.read(head) }
			val ext = detectExt(head.copyOf(maxOf(n, 0))) ?: return null
			val file = File(dir, "$base.$ext")
			return if (tmp.renameTo(file)) file else null
		} catch (e: Exception) {
			return null
		} finally {
			tmp.delete()
		}
	}

	fun origin(url: String) = URL(url).let { "${it.protocol}://${it.host}/" }

	private fun get(url: String, referer: String?): InputStream = (URL(url).openConnection() as HttpURLConnection).run {
		connectTimeout = 8000
		readTimeout = 15000
		setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) EweSticker")
		// image hosts often refuse hotlinking without the site's Referer
		referer?.let { setRequestProperty("Referer", it) }
		if (responseCode != 200) throw IOException("HTTP $responseCode for $url")
		inputStream
	}
}
