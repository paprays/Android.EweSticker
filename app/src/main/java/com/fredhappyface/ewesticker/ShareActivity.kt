package com.fredhappyface.ewesticker

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.fredhappyface.ewesticker.model.StickerPack
import com.fredhappyface.ewesticker.utilities.StickerFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val MAX_BYTES = 20 * 1024 * 1024

/** "Share" images from the gallery / chat apps into a pack: pick a pack (or name a new one) and done. */
class ShareActivity : AppCompatActivity() {
	private val stickersDir by lazy { File(filesDir, "stickers") }

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		val uris = when (intent.action) {
			Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
			Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: listOf()
			else -> listOf()
		}
		val tree = PreferenceManager.getDefaultSharedPreferences(this).getString("stickerDirPath", null)
		if (uris.isEmpty() || tree == null) {
			toast(if (tree == null) "先打开 EweSticker 选择贴纸文件夹" else "没有收到图片")
			finish()
			return
		}

		val packs = (stickersDir.listFiles { f -> f.isDirectory && !f.name.startsWith("__") && !f.name.startsWith(".") } ?: arrayOf())
			.associate { it.name to StickerPack(it).label }
		val order = File(stickersDir, ".order").takeIf { it.isFile }?.readLines() ?: listOf()
		val col = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(dp(20), dp(16), dp(20), dp(16))
		}
		col.addView(TextView(this).apply {
			text = "把 ${uris.size} 张图存到："
			textSize = 18f
			setPadding(0, 0, 0, dp(8))
		})
		for (p in StickerFiles.orderPacks(packs.keys, order, naturalOrder())) {
			col.addView(Button(this).apply {
				text = packs[p]
				isAllCaps = false
				setOnClickListener { save(uris, tree, p) }
			}, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
		}
		val input = EditText(this).apply { hint = "或输入新合集名"; isSingleLine = true }
		col.addView(input)
		col.addView(Button(this).apply {
			text = "新建合集并保存"
			setOnClickListener {
				val p = StickerFiles.packName(input.text.toString())
				if (p == null) toast("先输入合集名") else save(uris, tree, p)
			}
		})
		setContentView(ScrollView(this).apply { addView(col) })
	}

	private fun save(uris: List<Uri>, tree: String, pack: String) {
		lifecycleScope.launch(Dispatchers.IO) {
			var saved = 0
			var dups = 0
			var bad = 0
			var unsynced = 0
			var unreadable = 0
			val existing = stickersDir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") && it.parentFile?.name?.startsWith("__") != true }.toMutableList()
			val dir = File(stickersDir, pack).apply { mkdirs() }
			for (uri in uris) {
				val bytes = try {
					contentResolver.openInputStream(uri)?.use { it.readBytes() }
				} catch (e: Exception) {
					null
				}
				val ext = bytes?.takeIf { it.size <= MAX_BYTES }?.let { StickerFiles.imageExt(it.copyOf(minOf(16, it.size))) }
				if (bytes == null) {
					unreadable++
					continue
				}
				if (ext == null) {
					bad++
					continue
				}
				val tmp = File(cacheDir, "share.tmp").apply { writeBytes(bytes) }
				if (StickerFiles.findDuplicate(tmp, existing) != null) {
					dups++
					continue
				}
				val base = (DocumentFile.fromSingleUri(this@ShareActivity, uri)?.name ?: "share")
					.substringBeforeLast('.').replace(Regex("[/\\\\:*?\"<>|\\s]+"), "_").trimStart('.', '_').take(40)
					.ifEmpty { "share" }
				val dest = tmp.copyTo(StickerFiles.uniqueFile(dir, "$base.$ext"))
				existing += dest
				// without the source copy a later re-import would drop it, so say so
				if (!StickerFiles.sourceAdd(this@ShareActivity, tree, pack, dest)) unsynced++
				saved++
			}
			// an open keyboard reloads its packs when this changes (ImageKeyboard.onStartInputView)
			PreferenceManager.getDefaultSharedPreferences(this@ShareActivity).edit()
				.putLong("importedAt", System.currentTimeMillis()).apply()
			val label = StickerPack(dir).label
			withContext(Dispatchers.Main) {
				toast(
					"已存 $saved 张到「$label」" +
						(if (dups > 0) "，$dups 张已存在" else "") +
						(if (bad > 0) "，$bad 个不是图片" else "") +
						(if (unreadable > 0) "，$unreadable 个读不到（来源 App 没给权限）" else "") +
						(if (unsynced > 0) "，$unsynced 张没写进贴纸文件夹" else ""),
				)
				if (saved == 0) dir.takeIf { it.list().isNullOrEmpty() }?.delete()
				finish()
			}
		}
	}

	private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

	private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
