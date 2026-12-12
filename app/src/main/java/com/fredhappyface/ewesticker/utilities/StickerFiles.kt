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

	// ---- source folder (SAF tree chosen in the app) ----
	// shortcut: packs are looked up one level below the chosen folder (or the folder itself);
	// deeper nesting is not mirrored, only the keyboard copy changes.

	private fun packDir(context: Context, tree: String, pack: String, create: Boolean): DocumentFile? {
		val root = DocumentFile.fromTreeUri(context, Uri.parse(tree)) ?: return null
		if (root.name == pack) return root
		return root.findFile(pack)?.takeIf { it.isDirectory } ?: if (create) root.createDirectory(pack) else null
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

	/** Blocking. Writes [file] into [pack] in the source folder under the same name; true on success. */
	fun sourceAdd(context: Context, tree: String, pack: String, file: File): Boolean {
		return try {
			val dir = packDir(context, tree, pack, true) ?: return false
			val mime = Utils.getMimeType(file) ?: "application/octet-stream"
			val doc = dir.findFile(file.name) ?: dir.createFile(mime, file.name) ?: return false
			val out = context.contentResolver.openOutputStream(doc.uri, "wt") ?: return false
			out.use { o -> file.inputStream().use { it.copyTo(o) } }
			true
		} catch (e: Exception) {
			false
		}
	}
}
