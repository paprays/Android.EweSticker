package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Sticker management from the keyboard: the internal copy (filesDir/stickers/<pack>/) is changed at once,
 * and the same change is written to the user's source folder so a later re-import keeps it.
 */
object StickerFiles {
	/** Pack name from free text: no path separators, not hidden/internal, at most 20 chars. */
	fun packName(text: String): String? =
		text.replace(Regex("[/\\\\:*?\"<>|\\s]+"), "").trimStart('.', '_').take(20).ifEmpty { null }

	/** [name] in [dir], or name-1, name-2 ... if taken. */
	fun uniqueFile(dir: File, name: String): File {
		var f = File(dir, name)
		var i = 1
		val base = name.substringBeforeLast('.')
		val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
		while (f.exists()) f = File(dir, "$base-${i++}$ext")
		return f
	}

	/** Copy (or move) [file] into pack [pack] under [root]; returns the new file. */
	fun putInPack(file: File, root: File, pack: String, move: Boolean): File {
		val dir = File(root, pack).apply { mkdirs() }
		if (file.parentFile?.canonicalPath == dir.canonicalPath) return file
		val dest = file.copyTo(uniqueFile(dir, file.name))
		if (move) delete(file)
		return dest
	}

	/** Delete [file] and its pack folder once empty. */
	fun delete(file: File) {
		file.delete()
		file.parentFile?.takeIf { it.list().isNullOrEmpty() }?.delete()
	}

	// ---- pack metadata shared with tools/sticker_web.py ----

	/** Deleted stickers go to <root>/.trash/<pack>/ (dot folder: never imported as a pack). */
	const val TRASH = ".trash"

	/** .tags: one "file name<TAB>text" per line; the text is matched by the keyboard search. */
	fun parseTags(text: String): Map<String, String> =
		text.lineSequence().mapNotNull { line ->
			val i = line.indexOf('\t')
			if (i <= 0) null else line.substring(0, i) to line.substring(i + 1).trim()
		}.filter { it.second.isNotEmpty() }.toMap()

	/** Packs listed in <root>/.order come first in that order, the rest follow by [byName]. */
	fun orderPacks(packs: Collection<String>, order: List<String>, byName: Comparator<String>): List<String> {
		val listed = order.map { it.trim() }.filter { it in packs }.distinct()
		return listed + packs.filter { it !in listed }.sortedWith(byName)
	}

	/** A sticker among [candidates] with exactly the same bytes as [file], if any. */
	fun findDuplicate(file: File, candidates: Iterable<File>): File? {
		val len = file.length()
		val bytes by lazy { file.readBytes() }
		return candidates.firstOrNull { it.length() == len && it.canonicalPath != file.canonicalPath && it.readBytes().contentEquals(bytes) }
	}

	/** File extension from the image header, or null if it is not a supported image. */
	fun imageExt(head: ByteArray): String? = when {
		head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "GIF8" -> "gif"
		head.size >= 4 && head[0] == 0x89.toByte() && String(head, 1, 3, Charsets.ISO_8859_1) == "PNG" -> "png"
		head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> "jpg"
		head.size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
		else -> null
	}

	// ---- source folder (SAF tree chosen in the app) ----
	// [pack] may be a path such as ".trash/joke"; segments are created as needed.

	private fun packDir(context: Context, tree: String, pack: String, create: Boolean): DocumentFile? {
		val root = DocumentFile.fromTreeUri(context, Uri.parse(tree)) ?: return null
		if (root.name == pack) return root
		var dir: DocumentFile = root
		for (seg in pack.split('/').filter { it.isNotEmpty() }) {
			dir = dir.findFile(seg)?.takeIf { it.isDirectory } ?: (if (create) dir.createDirectory(seg) else null) ?: return null
		}
		return dir
	}

	/** Blocking. Removes [name] from [pack] in the source folder; true if it is gone. */
	fun sourceDelete(context: Context, tree: String, pack: String, name: String): Boolean {
		return try {
			val f = packDir(context, tree, pack, false)?.findFile(name) ?: return true
			f.delete()
		} catch (e: Exception) {
			false
		}
	}

	/** Blocking. Writes [file] into [pack] in the source folder as [name]; true on success. */
	fun sourceAdd(context: Context, tree: String, pack: String, file: File, name: String = file.name): Boolean {
		return try {
			val dir = packDir(context, tree, pack, true) ?: return false
			// dot-files (.cover, .name) get no mime, so the provider does not append an extension
			val mime = if (name.startsWith(".")) "application/octet-stream" else Utils.getMimeType(file) ?: "application/octet-stream"
			val doc = dir.findFile(name) ?: dir.createFile(mime, name) ?: return false
			val out = context.contentResolver.openOutputStream(doc.uri, "wt") ?: return false
			out.use { o -> file.inputStream().use { it.copyTo(o) } }
			true
		} catch (e: Exception) {
			false
		}
	}

	/** Blocking. Moves [name] from pack [from] to pack [to] in the source folder, using [copy] as the bytes. */
	fun sourceMove(context: Context, tree: String, from: String, to: String, copy: File, name: String): Boolean =
		sourceAdd(context, tree, to, copy, name) && sourceDelete(context, tree, from, name)
}
