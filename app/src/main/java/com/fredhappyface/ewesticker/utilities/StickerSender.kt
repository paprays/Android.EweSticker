package com.fredhappyface.ewesticker.utilities

import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import coil.ImageLoader
import coil.request.ImageRequest
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The StickerSender Class used to contain all of the methods used for sending a sticker to an
 * InputConnection
 *
 * @property context: application baseContext
 * @property toaster: an instance of Toaster (used to store an error state for later reporting to the
 * user)
 * @property internalDir: the internal /stickers directory used when creating a compat sticker
 * @property currentInputConnection: the currentInputConnection. i.e. the input field that the
 * keyboard is going to send a sticker to
 * @property currentInputEditorInfo: currentInputEditorInfo. i.e. info on the input field that the
 * keyboard is going to send a sticker to
 * @property compatCache: used to track previous x converted compat stickers
 * @property imageLoader: coil imageLoader object used to convert a sticker file to a drawable ready
 * for writing to a compat sticker
 * @property isPngFallback: is a png fallback enabled
 */
class StickerSender(
	private val context: Context,
	private val toaster: Toaster,
	private val internalDir: File,
	private val currentInputConnection: InputConnection?,
	private val currentInputEditorInfo: EditorInfo?,
	private val compatCache: Cache,
	private val imageLoader: ImageLoader,
	private val isPngFallback: Boolean,
) {

	private val supportedMimes = this.currentInputEditorInfo?.contentMimeTypes ?: emptyArray()
	private val packageName = this.currentInputEditorInfo?.packageName
	private val authority = "${context.packageName}.inputcontent"

	init {
		XLog.i("Connecting to $packageName which supports [${supportedMimes.joinToString(", ")}]")
	}

	/**
	 * Wrapper function to display a toast message to the user
	 *
	 * @param message String
	 */
	private fun showToast(message: String) {
		CoroutineScope(Dispatchers.Main).launch {
			toaster.toast(message)
		}
	}

	/**
	 * In the event that a mimetype is unsupported by a InputConnectionCompat (looking at you,
	 * Signal) create a temporary png and send that. In the event that png is not supported, alert
	 * the user.
	 *
	 * @param file: File
	 */
	private suspend fun createCompatSticker(file: File): File? {
		val compatStickerName = file.hashCode().toString()
		val compatSticker = File(internalDir, "__compatSticker__/$compatStickerName.png")

		if (!compatSticker.exists()) {
			XLog.i("Create a fallback png sticker '__compatSticker__/$compatStickerName.png'")

			compatSticker.parentFile?.mkdirs()
			try {
				val request = ImageRequest.Builder(context)
					.data(file)
					.target { result ->
						val bitmap = result.toBitmap()
						bitmap.compress(
							Bitmap.CompressFormat.PNG,
							90,
							FileOutputStream(compatSticker),
						)
					}
					.build()
				imageLoader.execute(request)
			} catch (ignore: IOException) {
				showToast(context.getString(R.string.fallback_041))
				return null
			}
		}

		compatCache.add(compatStickerName)?.let {
			File(internalDir, "__compatSticker__/$it.png").delete()
		}

		return compatSticker
	}

	/**
	 * Main method to send a sticker to an InputConnectionCompat, this attempts to send via the happy path (assuming the
	 * InputConnectionCompat supports the stickers mime type. Otherwise attempts falling back to png, and then finally if that fails,
	 * opening a share sheet
	 */
	fun sendSticker(file: File) {
		if (packageName in TENCENT_APPS && doTencentCommit(file)) return
		val stickerType = Utils.getMimeType(file) ?: "__unknown__"

		// Try and only send as is if the app explicitly supports it
		// Note: Many apps do not support svg, so send as png regardless!
		if ((stickerType in supportedMimes
				|| "image/*" in supportedMimes && stickerType.startsWith("image/")
				|| "video/*" in supportedMimes && stickerType.startsWith("video/"))
			&& stickerType != "image/svg+xml"
		) {
			if (!doCommitContent(stickerType, file)) {
				CoroutineScope(Dispatchers.Main).launch {
					doFallbackCommitContent(stickerType, file)
				}
			}
		} else {
			CoroutineScope(Dispatchers.Main).launch {
				doFallbackCommitContent(stickerType, file)
			}
		}

	}

	/**
	 * WeChat and QQ ignore commitContent GIFs (sent as still images); both handle Sogou's private
	 * command and send GIFs as animated stickers when the IME id contains "com.tencent.qqpinyin".
	 * shortcut: performPrivateCommand returns true even if the app ignores it, so there is no fallback
	 * once the command is delivered; revisit if a Tencent update drops the command.
	 */
	private fun doTencentCommit(file: File): Boolean {
		val ic = currentInputConnection ?: return false
		val sent = if (packageName == "com.tencent.mm") upscaledForWeChat(file) else file
		val uri = FileProvider.getUriForFile(context, authority, sent)
		context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
		XLog.i("Sending ${file.name} to $packageName via com.sogou.inputmethod.exp.commit")
		return ic.performPrivateCommand(
			"com.sogou.inputmethod.exp.commit",
			Bundle().apply { putParcelable("EXP_PATH_URI", uri) },
		)
	}

	/**
	 * WeChat shows a sticker at its own pixel size, so a 100px one is tiny on a high-dpi screen (QQ
	 * scales stickers itself). Returns a copy of a small gif/png/jpeg scaled up to
	 * GifScaler.MIN_SIDE, cached in __upscaled__, or [file] itself when no copy is needed or possible.
	 * shortcut: runs on the main thread on first send, and the cache only empties on re-import;
	 * move it to a coroutine / prune it if either ever shows.
	 */
	private fun upscaledForWeChat(file: File): File {
		val type = Utils.getMimeType(file)
		if (type != "image/gif" && type != "image/png" && type != "image/jpeg") return file
		val name = "${file.absolutePath.hashCode()}_${file.length()}_${file.lastModified()}.${file.extension}"
		val out = File(internalDir, "__upscaled__/$name")
		if (out.exists()) return out
		try {
			val bytes = if (type == "image/gif") {
				val gif = file.readBytes()
				val (w, h) = GifScaler.size(gif)
				val k = GifScaler.factor(w, h)
				if (k == 1) return file
				GifScaler.scale(gif, k)
			} else {
				val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
				BitmapFactory.decodeFile(file.path, bounds)
				val k = GifScaler.factor(bounds.outWidth, bounds.outHeight)
				if (k == 1) return file
				val bmp = BitmapFactory.decodeFile(file.path) ?: return file
				val big = Bitmap.createScaledBitmap(bmp, bmp.width * k, bmp.height * k, true)
				val format = if (type == "image/png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
				ByteArrayOutputStream().also { big.compress(format, 95, it) }.toByteArray()
			}
			out.parentFile?.mkdirs()
			// write then rename, so a half-written file is never cached and sent
			val tmp = File(out.path + ".tmp")
			tmp.writeBytes(bytes)
			if (!tmp.renameTo(out)) return file
			XLog.i("Upscaled ${file.name} for WeChat (${file.length()} -> ${out.length()} bytes)")
			return out
		} catch (e: Exception) {
			XLog.e("Could not upscale ${file.name}, sending it as is", e)
			return file
		}
	}

	/**
	 * Called by sendSticker. Send a sticker file to a InputConnectionCompat
	 *
	 * @param mimeType String
	 * @param file File
	 * @return success Boolean
	 */
	private fun doCommitContent(mimeType: String, file: File): Boolean {
		XLog.i("Sending ${file.name} ($mimeType) to ${this.packageName}")
		val inputContentInfoCompat = InputContentInfoCompat(
			FileProvider.getUriForFile(
				context,
				authority,
				file,
			),
			ClipDescription(file.name, arrayOf(mimeType)),
			null,
		)

		if (currentInputConnection != null && currentInputEditorInfo != null) {

			return InputConnectionCompat.commitContent(
				currentInputConnection,
				currentInputEditorInfo,
				inputContentInfoCompat,
				InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
				null,
			)
		}
		return false
	}

	/**
	 * Called by sendSticker. Otherwise attempts falling back to png, and then finally if that fails, opening a
	 * share sheet to send the sticker
	 *
	 * @param mimeType String
	 * @param file File
	 */
	private suspend fun doFallbackCommitContent(mimeType: String, file: File) {

		if (isPngFallback && ("image/png" in supportedMimes || "image/*" in supportedMimes)) {
			val compatSticker = createCompatSticker(file)
			if (compatSticker != null) {
				if (!doCommitContent("image/png", compatSticker)) {
					openShareSheet(mimeType, file)
				}
				return
			}
		}
		openShareSheet(mimeType, file)

	}

	/**
	 * Called by doFallbackCommitContent. Opens a share sheet to send the sticker
	 *
	 * @param mimeType String
	 * @param file File
	 */
	private fun openShareSheet(mimeType: String, file: File) {
		XLog.i("$packageName reports that is doesn't support png over its InputConnectionCompat, so open a share sheet")
		val uri = FileProvider.getUriForFile(
			context,
			authority,
			file,
		)

		val shareIntent = Intent().apply {
			action = Intent.ACTION_SEND
			putExtra(Intent.EXTRA_STREAM, uri)
			type = mimeType
		}

		shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		shareIntent.setPackage(packageName)

		val chooserIntent = Intent.createChooser(shareIntent, "Share Sticker")
		chooserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		context.startActivity(chooserIntent)
	}

	private companion object {
		val TENCENT_APPS = setOf("com.tencent.mm", "com.tencent.mobileqq")
	}
}
