package com.fredhappyface.ewesticker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.SeekBar.OnSeekBarChangeListener
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import coil.load
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.utilities.OnlineSearch
import com.fredhappyface.ewesticker.utilities.OnlineSource
import com.fredhappyface.ewesticker.utilities.StickerImporter
import com.fredhappyface.ewesticker.utilities.Toaster
import com.fredhappyface.ewesticker.utilities.startLogger
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.noties.markwon.Markwon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** MainActivity class inherits from the AppCompatActivity class - provides the settings view */
class MainActivity : AppCompatActivity() {
	// onCreate
	private lateinit var sharedPreferences: SharedPreferences
	private lateinit var backupSharedPreferences: SharedPreferences
	private lateinit var contextView: View
	private lateinit var toaster: Toaster

	/**
	 * Sets up content view, shared prefs, etc.
	 *
	 * @param savedInstanceState saved state
	 */
	override fun onCreate(savedInstanceState: Bundle?) {
		// Inflate view
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_main)

		startLogger(filesDir)

		XLog.i("=".repeat(80))
		XLog.i("Loaded $packageName:$localClassName")

		val markwon: Markwon = Markwon.create(this)
		val featuresText = findViewById<TextView>(R.id.features_text)
		markwon.setMarkdown(featuresText, getString(R.string.features_text))

		val linksText = findViewById<TextView>(R.id.links_text)
		markwon.setMarkdown(linksText, getString(R.string.links_text))

		// Set late-init attrs
		this.sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
		this.backupSharedPreferences =
			this.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)

		XLog.i("Loading private shared preferences: ${this.sharedPreferences.all}")
		XLog.i("Loading backup shared preferences: ${this.backupSharedPreferences.all}")
		this.contextView = findViewById(R.id.activityMainRoot)
		this.toaster = Toaster(baseContext)
		refreshStickerDirPath()
		// Update UI with config
		seekBar(findViewById(R.id.iconsPerXSb), findViewById(R.id.iconsPerXLbl), "iconsPerX", 3)
		seekBar(findViewById(R.id.iconSizeSb), findViewById(R.id.iconSizeLbl), "iconSize", 80, 20)
		toggle(findViewById(R.id.showBackButton), "showBackButton", true) {}
		toggle(findViewById(R.id.showSearchButton), "showSearchButton", true) {}
		toggle(findViewById(R.id.vibrate), "vibrate", true) {}
		toggle(findViewById(R.id.vertical), "vertical") { isChecked: Boolean ->
			findViewById<SeekBar>(R.id.iconSizeSb).isEnabled = !isChecked
		}
		toggle(findViewById(R.id.restoreOnClose), "restoreOnClose", false) {}
		toggle(findViewById(R.id.scroll), "scroll", false) {}
		toggle(findViewById(R.id.insensitive_sort), "insensitiveSort", false) {}
		toggle(findViewById(R.id.pngFallback), "isPngFallback", true) {}
		refreshOnlineSources()

		val versionText: TextView = findViewById(R.id.versionText)
		var version = getString(R.string.version_text)
		try {
			val packageInfo = packageManager.getPackageInfo(packageName, 0)
			version = packageInfo.versionName ?: version
		} catch (_: PackageManager.NameNotFoundException) {
		}

		versionText.text = version
		XLog.i("Version: $version")

	}

	/**
	 * Handles ACTION_OPEN_DOCUMENT_TREE result and adds stickerDirPath, lastUpdateDate to
	 * this.sharedPreferences and resets recentCache, compatCache
	 */
	private val chooseDirResultLauncher =
		registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
			if (result.resultCode == Activity.RESULT_OK) {
				val editor = sharedPreferences.edit()
				val uri = result.data?.data
				val stickerDirPath = result.data?.data.toString()
				val contentResolver = applicationContext.contentResolver

				val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
					Intent.FLAG_GRANT_WRITE_URI_PERMISSION
				if (uri != null) {
					contentResolver.takePersistableUriPermission(uri, takeFlags)
				}

				editor.putString("stickerDirPath", stickerDirPath)
				editor.putString("lastUpdateDate", Calendar.getInstance().time.toString())
				editor.putString("recentCache", "")
				editor.putString("compatCache", "")
				editor.apply()
				refreshStickerDirPath()
				importStickers(stickerDirPath)
			}
		}

	private val saveFileLauncher =
		registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
			if (result.resultCode == RESULT_OK) {
				result.data?.data?.also { uri ->
					val dateFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)
					val currentDate = Date()
					val logFileName = dateFormatter.format(currentDate)
					val file = File(filesDir, "logs/$logFileName")
					if (file.exists()) {
						contentResolver.openOutputStream(uri)?.use { outputStream ->
							file.inputStream().use { inputStream ->
								inputStream.copyTo(outputStream)
							}
						}
					}
				}
			}
		}

	/**
	 * Called on button press to launch settings
	 *
	 * @param ignoredView: View
	 */
	fun enableKeyboard(ignoredView: View) {
		val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
		startActivity(intent)
	}

	/**
	 * Called on button press to choose a new directory
	 *
	 * @param ignoredView: View
	 */
	fun chooseDir(ignoredView: View) {
		val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
		intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		chooseDirResultLauncher.launch(intent)
	}

	/**
	 * Called on button press to save logs
	 *
	 * @param ignoredView: View
	 */
	fun saveLogs(ignoredView: View) {
		val saveIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
			addCategory(Intent.CATEGORY_OPENABLE)
			type = "text/plain"
			putExtra(Intent.EXTRA_TITLE, "ewesticker.log")
		}
		saveFileLauncher.launch(saveIntent)
	}

	/**
	 * reloadStickers
	 *
	 * Call this function when a user taps the reload stickers button. If we have a set stickerDirPath, call importStickers()
	 *
	 * @param ignoredView: View
	 */
	fun reloadStickers(ignoredView: View) {
		val stickerDirPath = this.sharedPreferences.getString(
			"stickerDirPath",
			null,
		)
		if (stickerDirPath != null) {
			importStickers(stickerDirPath)
		} else {
			this.toaster.toast(
				getString(R.string.imported_034),
			)
		}
	}

	/** Import files from storage to internal directory */
	private fun importStickers(stickerDirPath: String) {
		toaster.toast(getString(R.string.imported_010))
		val button = findViewById<Button>(R.id.updateStickerPackInfoBtn)
		val button2 = findViewById<Button>(R.id.reloadStickerPackInfoBtn)
		val progressBar = findViewById<LinearProgressIndicator>(R.id.linearProgressIndicator)
		button.isEnabled = false
		button2.isEnabled = false

		lifecycleScope.launch(Dispatchers.IO) {
			val totalStickers =
				StickerImporter(baseContext, toaster, progressBar).importStickers(stickerDirPath)

			withContext(Dispatchers.Main) {
				if (toaster.messages.size > 0) {
					toaster.toastOnMessages()
				} else {
					toaster.toast(getString(R.string.imported_020, totalStickers))
				}

				val editor = sharedPreferences.edit()
				editor.putInt("numStickersImported", totalStickers)
				editor.apply()
				refreshStickerDirPath()
				button.isEnabled = true
				button2.isEnabled = true
			}
		}
	}

	/**
	 * Add toggle logic for each toggle/ checkbox in the layout
	 *
	 * @param compoundButton CompoundButton
	 * @param sharedPrefKey String - Id/Key of the SharedPreferences to update
	 * @param sharedPrefDefault Boolean - default value (default=false)
	 * @param callback (Boolean) -> Unit - Add custom behaviour with a callback - for instance to
	 * disable some options
	 */
	private fun toggle(
		compoundButton: CompoundButton,
		sharedPrefKey: String,
		sharedPrefDefault: Boolean = false,
		callback: (Boolean) -> Unit,
	) {
		compoundButton.isChecked =
			this.backupSharedPreferences.getBoolean(sharedPrefKey, sharedPrefDefault)
		callback(compoundButton.isChecked)
		compoundButton.setOnCheckedChangeListener { _: CompoundButton?, isChecked: Boolean ->
			showChangedPrefText()
			callback(compoundButton.isChecked)
			val editor = this.backupSharedPreferences.edit()
			editor.putBoolean(sharedPrefKey, isChecked)
			editor.apply()
		}
	}

	/**
	 * Add seekbar logic for each seekbar in the layout
	 *
	 * @param seekBar SeekBar
	 * @param seekBarLabel TextView - the label with a value updated when the progress is changed
	 * @param sharedPrefKey String - Id/Key of the SharedPreferences to update
	 * @param sharedPrefDefault Int - default value
	 * @param multiplier Int - multiplier (used to update SharedPreferences and set the
	 * seekBarLabel)
	 */
	private fun seekBar(
		seekBar: SeekBar,
		seekBarLabel: TextView,
		sharedPrefKey: String,
		sharedPrefDefault: Int,
		multiplier: Int = 1,
	) {
		seekBarLabel.text =
			this.backupSharedPreferences.getInt(sharedPrefKey, sharedPrefDefault).toString()
		seekBar.progress =
			this.backupSharedPreferences.getInt(sharedPrefKey, sharedPrefDefault) / multiplier
		seekBar.setOnSeekBarChangeListener(
			object : OnSeekBarChangeListener {
				var progressMultiplier = sharedPrefDefault
				override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
					progressMultiplier = progress * multiplier
					seekBarLabel.text = progressMultiplier.toString()
				}

				override fun onStartTrackingTouch(seekBar: SeekBar) {}
				override fun onStopTrackingTouch(seekBar: SeekBar) {
					val editor = backupSharedPreferences.edit()
					editor.putInt(sharedPrefKey, progressMultiplier)
					editor.apply()
					showChangedPrefText()
				}
			},
		)
	}

	/** Reads saved sticker dir path from preferences */
	private fun refreshStickerDirPath() {
		findViewById<TextView>(R.id.stickerPackInfoPath).text =
			this.sharedPreferences.getString(
				"stickerDirPath", resources.getString(R.string.update_sticker_pack_info_path),
			)
		findViewById<TextView>(R.id.stickerPackInfoDate).text =
			this.sharedPreferences.getString(
				"lastUpdateDate", resources.getString(R.string.update_sticker_pack_info_date),
			)
		findViewById<TextView>(R.id.stickerPackInfoTotal).text =
			this.sharedPreferences.getInt("numStickersImported", 0).toString()
	}

	/** Reusable function to warn about changing preferences */
	private fun showChangedPrefText() {
		this.toaster.toast(
			getString(R.string.pref_000),
		)
	}

	fun addOnlineSource(ignoredView: View) = editOnlineSource(null)

	private fun saveOnlineSources(sources: List<OnlineSource>) {
		OnlineSearch.saveSources(backupSharedPreferences, sources)
		refreshOnlineSources()
	}

	/** One row per source: checkbox to enable, tap the name to edit/test/delete. */
	private fun refreshOnlineSources() {
		val box = findViewById<LinearLayout>(R.id.onlineSources)
		box.removeAllViews()
		val pad = (12 * resources.displayMetrics.density).toInt()
		OnlineSearch.loadSources(backupSharedPreferences).forEachIndexed { i, s ->
			val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
			row.addView(CheckBox(this).apply {
				isChecked = s.enabled
				contentDescription = "启用 ${s.name}"
				setOnCheckedChangeListener { _, checked ->
					val all = OnlineSearch.loadSources(backupSharedPreferences).toMutableList()
					all[i] = all[i].copy(enabled = checked)
					OnlineSearch.saveSources(backupSharedPreferences, all)
				}
			})
			row.addView(TextView(this).apply {
				text = "${s.name}\n${s.url}"
				setPadding(pad, pad, pad, pad)
				setOnClickListener { editOnlineSource(i) }
			}, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
			box.addView(row)
		}
	}

	private fun editOnlineSource(index: Int?) {
		val sources = OnlineSearch.loadSources(backupSharedPreferences).toMutableList()
		val old = index?.let { sources[it] } ?: OnlineSource("", "https://", "data-original")
		val dp = resources.displayMetrics.density
		val form = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			val p = (20 * dp).toInt()
			setPadding(p, p / 2, p, 0)
		}
		fun field(label: String, value: String): EditText {
			form.addView(TextView(this).apply { text = label })
			return EditText(this).apply { setText(value); isSingleLine = true }.also { form.addView(it) }
		}
		val name = field("名称", old.name)
		val url = field("搜索网址（关键词的位置写 {q}）", old.url)
		val attr = field("图片地址所在的属性名（在网页源码里找，例如 data-original）", old.attr)
		val keyword = field("测试关键词", "哈哈")
		val status = TextView(this).also { form.addView(it) }
		val thumbs = LinearLayout(this)
		form.addView(HorizontalScrollView(this).apply { addView(thumbs) })

		fun readForm(): OnlineSource? {
			val s = OnlineSource(name.text.toString().trim(), url.text.toString().trim(), attr.text.toString().trim(), old.enabled)
			status.text = when {
				s.name.isEmpty() -> "请填写名称"
				!s.url.startsWith("http") || "{q}" !in s.url -> "网址要以 http 开头，并且包含 {q}"
				!Regex("[A-Za-z0-9_:-]+").matches(s.attr) -> "属性名只能包含字母、数字、_ - :"
				else -> return s
			}
			return null
		}

		val dialog = AlertDialog.Builder(this)
			.setTitle(if (index == null) "添加来源" else "修改来源")
			.setView(ScrollView(this).apply { addView(form) })
			.setPositiveButton("保存", null)
			.setNeutralButton("测试", null)
			.apply {
				if (index != null) setNegativeButton("删除") { _, _ -> saveOnlineSources(sources.also { it.removeAt(index) }) }
			}
			.create()
		dialog.setOnShowListener {
			dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
				val s = readForm() ?: return@setOnClickListener
				if (index == null) sources.add(s) else sources[index] = s
				saveOnlineSources(sources)
				dialog.dismiss()
			}
			dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
				val s = readForm() ?: return@setOnClickListener
				val q = keyword.text.toString().trim().ifEmpty { "哈哈" }
				status.text = "正在测试…"
				thumbs.removeAllViews()
				lifecycleScope.launch {
					val result = withContext(Dispatchers.IO) { runCatching { OnlineSearch.searchUrls(s, q) } }
					result.onSuccess { urls ->
						status.text = if (urls.isEmpty()) "网页能打开，但没找到图片地址。检查属性名。" else "找到 ${urls.size} 张图，下面是前 8 张："
						val size = (72 * dp).toInt()
						urls.take(8).forEach { u ->
							thumbs.addView(ImageView(this@MainActivity).apply {
								load(u) { addHeader("Referer", OnlineSearch.origin(s.url)) }
							}, LinearLayout.LayoutParams(size, size))
						}
					}.onFailure { status.text = "打开网页失败：${it.message}" }
				}
			}
		}
		dialog.show()
	}
}
