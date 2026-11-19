package com.fredhappyface.ewesticker.utilities

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Search memes on doutula.com and download the hits into [dir] so the normal sticker path can send them.
 * shortcut: scrapes the search page HTML (`data-backup` attributes); update [parseImageUrls] if the site changes.
 */
object OnlineSearch {
	private const val MAX_RESULTS = 24
	private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
	private val IMG_RE = Regex("""data-backup="(https?://[^"]+\.(?:gif|jpe?g|png|webp))"""", RegexOption.IGNORE_CASE)

	fun parseImageUrls(html: String): List<String> =
		IMG_RE.findAll(html).map { it.groupValues[1] }.distinct().take(MAX_RESULTS).toList()

	/** File name for a URL: last path segment, lowercased (mime lookup is by extension), unsafe chars replaced. */
	fun fileNameFor(url: String): String =
		url.substringAfterLast('/').lowercase().replace(Regex("[^a-z0-9._-]"), "_")

	/** Blocking: call off the main thread. Returns the downloaded files in result order. */
	fun search(query: String, dir: File): List<File> {
		dir.mkdirs()
		val now = System.currentTimeMillis()
		dir.listFiles()?.filter { now - it.lastModified() > MAX_AGE_MS }?.forEach { it.delete() }

		val html = get("https://www.doutula.com/search?keyword=" + URLEncoder.encode(query, "UTF-8"))
			.use { it.readBytes().toString(Charsets.UTF_8) }
		val urls = parseImageUrls(html)
		val pool = Executors.newFixedThreadPool(6)
		val jobs = urls.map { url ->
			pool.submit<File?> {
				val file = File(dir, fileNameFor(url))
				if (!file.exists()) {
					val tmp = File(dir, file.name + ".part")
					try {
						get(url).use { input -> tmp.outputStream().use { input.copyTo(it) } }
						tmp.renameTo(file)
					} catch (e: Exception) {
						tmp.delete()
					}
				}
				file.takeIf { it.exists() && it.length() > 0 }
			}
		}
		pool.shutdown()
		pool.awaitTermination(30, TimeUnit.SECONDS)
		return jobs.mapNotNull { if (it.isDone) it.get() else null }
	}

	private fun get(url: String) = (URL(url).openConnection() as HttpURLConnection).run {
		connectTimeout = 8000
		readTimeout = 15000
		setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) EweSticker")
		if (responseCode != 200) throw java.io.IOException("HTTP $responseCode for $url")
		inputStream
	}
}
