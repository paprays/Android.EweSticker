package com.fredhappyface.ewesticker.utilities

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.R

import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val MAX_FILES = 4096
private const val MAX_PACK_SIZE = 128
private const val BUFFER_SIZE = 64 * 1024 // 64 KB

/**
 * The StickerImporter class includes a helper function to import stickers from a user-selected
 * stickerDirPath (see importStickers). The class requires the application baseContext and an
 * instance of Toaster (in turn requiring the application baseContext)
 *
 * @property context: application baseContext
 * @property toaster: an instance of Toaster (used to store an error state for later reporting to the
 * user)
 * @property progressBar: LinearProgressIndicator that we update as we import stickers
 */
class StickerImporter(
	private val context: Context,
	private val toaster: Toaster,
	private val progressBar: LinearProgressIndicator?, // null when importing in the background (ReloadReceiver)
) {
	private val supportedMimes = Utils.getSupportedMimes()
	private val packSizes: MutableMap<String, Int> = mutableMapOf()
	private var detectedStickers = 0
	private var totalStickers = 0
	private val tmpDir = File(context.filesDir, "stickers.tmp")
	private var rootUri: Uri? = null

	private val mainHandler = Handler(Looper.getMainLooper())

	private fun updateProgressBar(currentProgress: Int, totalStickers: Int) {
		val progressPercentage = (currentProgress.toFloat() / totalStickers.toFloat()) * 100
		progressBar?.progress = progressPercentage.toInt()
	}

	/**
	 * Used by the ACTION_OPEN_DOCUMENT_TREE handler function to copy stickers from a
	 * stickerDirPath to the application internal storage for access later on by the
	 * keyboard
	 *
	 * @param stickerDirPath a URI to the stickers directory to import into EweSticker
	 */
	suspend fun importStickers(stickerDirPath: String): Int {
		// Copy into stickers.tmp and swap at the end, so a failed/killed import keeps the old stickers
		tmpDir.deleteRecursively()
		withContext(Dispatchers.Main) {
			progressBar?.visibility = View.VISIBLE
			progressBar?.isIndeterminate = true
		}

		XLog.i("Walking $stickerDirPath...")
		val root = DocumentFile.fromTreeUri(context, Uri.parse(stickerDirPath))
		rootUri = root?.uri
		val leafNodes = fileWalk(root)
		if (leafNodes.size > MAX_FILES) {
			XLog.w("Found more than $MAX_FILES stickers, notify user")
			toaster.setMessage(context.getString(R.string.imported_031, MAX_FILES))
		}

		withContext(Dispatchers.Main) {
			progressBar?.isIndeterminate = false
		}
		if (leafNodes.isEmpty()) {
			// unreadable/empty source folder: keep what the keyboard has
			XLog.w("No files found in $stickerDirPath, keeping old stickers")
			withContext(Dispatchers.Main) { progressBar?.visibility = View.GONE }
			return 0
		}

		// Perform concurrent file copy operations
		XLog.i("Perform concurrent file copy operations...")
		withContext(Dispatchers.IO) {
			leafNodes.take(MAX_FILES).mapIndexed { index, file ->
				async {
					importSticker(file)
					mainHandler.post {
						updateProgressBar(index + 1, leafNodes.size)
					}
				}
			}.awaitAll()
		}

		withContext(Dispatchers.Main) {
			progressBar?.visibility = View.GONE
		}

		XLog.i("Copied $totalStickers / $detectedStickers")
		val stickersDir = File(context.filesDir, "stickers")
		stickersDir.deleteRecursively()
		if (!tmpDir.renameTo(stickersDir)) XLog.e("Could not move $tmpDir to $stickersDir")
		// importedAt tells an already-running keyboard to reload its packs (ImageKeyboard.onStartInputView)
		PreferenceManager.getDefaultSharedPreferences(context).edit()
			.putInt("numStickersImported", totalStickers)
			.putLong("importedAt", System.currentTimeMillis())
			.apply()

		return totalStickers
	}

	/**
	 * Copies stickers from source to internal storage
	 *
	 * @param sticker sticker to copy over
	 *
	 * @return 1 if sticker imported successfully else 0
	 */
	private suspend fun importSticker(sticker: DocumentFile) {
		val parentDir = sticker.parentFile?.name ?: "__default__"
		val name = sticker.name ?: return
		if (name.startsWith(".")) {
			// pack metadata is copied as-is; other dot-files (.nomedia, .trashed-*) are skipped silently
			if (sticker.parentFile?.uri == rootUri) {
				// pack order and per-file search text, land in stickers/.order, stickers/.tags
				if (name == ".order" || name == ".tags") copyToPack(sticker, "", name)
			} else if (name == ".cover" || name == ".name") {
				copyToPack(sticker, parentDir, name)
			}
			return
		}
		val packSize = packSizes[parentDir] ?: 0
		if (packSize > MAX_PACK_SIZE) {
			XLog.w("Found more than $MAX_PACK_SIZE stickers in '$parentDir', notify user")
			toaster.setMessage(context.getString(R.string.imported_032, MAX_PACK_SIZE, parentDir))
			return
		}
		if (sticker.type !in supportedMimes) {
			XLog.w("'$parentDir/${sticker.name}' is not a supported mimetype (${sticker.type}), notify user")
			toaster.setMessage(
				context.getString(
					R.string.imported_033,
					sticker.type,
					parentDir,
					sticker.name
				)
			)
			return
		}
		packSizes[parentDir] = packSize + 1
		if (copyToPack(sticker, parentDir, name)) totalStickers++
	}

	/** Copy [file] to filesDir/stickers/[pack]/[name]; true on success */
	private suspend fun copyToPack(file: DocumentFile, pack: String, name: String): Boolean {
		val contentResolver = context.contentResolver
		try {
			val inputStream = contentResolver.openInputStream(file.uri)
			if (inputStream != null) {
				val destSticker = if (pack.isEmpty()) File(tmpDir, name) else File(tmpDir, "$pack/$name")
				destSticker.parentFile?.mkdirs()

				withContext(Dispatchers.IO) {
					inputStream.buffered(BUFFER_SIZE).use { input ->
						destSticker.outputStream().buffered(BUFFER_SIZE).use { output ->
							input.copyTo(output)
						}
					}
				}
				withContext(Dispatchers.IO) {
					inputStream.close()
				}
				return true
			}
		} catch (e: IOException) {
			XLog.e("There was an IOException when copying '$pack/$name'!")
			XLog.e(e)
		}
		return false
	}

	/**
	 * Get a MutableSet of DocumentFiles from a root node
	 *
	 * @param rootNode parent dir to get all files from
	 * @return MutableSet<DocumentFile> set of files
	 */
	private fun fileWalk(rootNode: DocumentFile?): Set<DocumentFile> {
		val leafNodes = mutableSetOf<DocumentFile>()
		val stack = ArrayDeque<DocumentFile?>()

		rootNode?.let { stack.addLast(it) }

		while (stack.isNotEmpty() && leafNodes.size < MAX_FILES) {
			val currentFile = stack.removeLast()

			currentFile?.listFiles()?.forEach { file ->
				if (file.isFile) {
					leafNodes.add(file)
					detectedStickers++

					if (leafNodes.size > MAX_FILES + 1) {
						XLog.w("Found more than ${MAX_FILES + 1} stickers, so returning early")
						return leafNodes
					}
				} else if (file.isDirectory && file.name?.startsWith(".") != true) {
					stack.addLast(file)
				}
			}
		}
		return leafNodes
	}
}
