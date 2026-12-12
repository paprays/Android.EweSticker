package com.fredhappyface.ewesticker

import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.iterator
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.Coil
import coil.ImageLoader
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.SvgDecoder
import coil.decode.VideoFrameDecoder
import coil.imageLoader
import coil.load
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.adapter.StickerPackAdapter
import com.fredhappyface.ewesticker.model.StickerPack
import com.fredhappyface.ewesticker.utilities.Cache
import com.fredhappyface.ewesticker.utilities.OnlineSearch
import com.fredhappyface.ewesticker.utilities.StickerClickListener
import com.fredhappyface.ewesticker.utilities.StickerFiles
import com.fredhappyface.ewesticker.utilities.StickerSender
import com.fredhappyface.ewesticker.utilities.Toaster
import com.fredhappyface.ewesticker.utilities.startLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.min

private const val SWIPE_THRESHOLD = 1
private const val SWIPE_VELOCITY_THRESHOLD = 1

/**
 * ImageKeyboard class inherits from the InputMethodService class - provides the keyboard
 * functionality
 */
class ImageKeyboard : InputMethodService(), StickerClickListener {
	// onCreate
	//  Shared Preferences
	private lateinit var sharedPreferences: SharedPreferences
	private lateinit var backupSharedPreferences: SharedPreferences

	// sticker file name -> times sent; orders stickers within a pack and packs in the tab bar
	// shortcut: keyed by file name so moves keep the count; same-named files in two packs share it
	private lateinit var usage: SharedPreferences
	private var packOrder: List<String> = listOf()
	private var restoreOnClose = false
	private var vertical = false
	private var scroll = false
	private var vibrate = false
	private var iconsPerX = 0
	private var iconSize = 0
	private var insensitiveSort = false
	private var isPngFallback = true

	//  Constants
	private lateinit var internalDir: File
	private var totalIconPadding = 0
	private lateinit var toaster: Toaster

	//  Load Packs
	private lateinit var loadedPacks: HashMap<String, StickerPack>
	private var allStickers: List<File> = listOf()
	private var activePack = ""
	// Text typed with the previous IME and used as the search keyword; removed when a result is sent
	private var typedKeyword: String? = null
	// Last online search; offered as a new pack name when saving a result
	private var lastQuery = ""

	//  Caches
	private var compatCache = Cache()
	private var recentCache = Cache()

	// onStartInput
	private lateinit var stickerSender: StickerSender

	// onCreateInputView
	private lateinit var keyboardRoot: ViewGroup
	private lateinit var packsList: ViewGroup
	private lateinit var packContent: ViewGroup
	private var keyboardHeight = 0
	private var fullIconSize = 0
	private var qwertyWidth = 0

	// "importedAt" pref the loaded packs came from; a newer one means a background re-import happened
	private var packsImportedAt = 0L

	private lateinit var gestureDetector: GestureDetector

	/**
	 * When the activity is created...
	 * - ensure coil can decode (and display) animated images
	 * - set the internal sticker dir, icon-padding, icon-size, icons-per-col, caches and
	 * loaded-packs
	 */
	override fun onCreate() {
		// Misc
		super.onCreate()
		startLogger(filesDir)

		XLog.i("=".repeat(80))
		XLog.i("Loaded $packageName:${javaClass.name}")

		val scale = baseContext.resources.displayMetrics.density
		// Setup coil
		val imageLoader =
			ImageLoader.Builder(baseContext)
				.components {
					if (SDK_INT >= 28) {
						add(ImageDecoderDecoder.Factory())
					} else {
						add(GifDecoder.Factory())
					}
					add(VideoFrameDecoder.Factory())
					add(SvgDecoder.Factory())
				}
				.build()
		Coil.setImageLoader(imageLoader)
		//  Shared Preferences
		this.sharedPreferences = PreferenceManager.getDefaultSharedPreferences(baseContext)
		this.usage = this.getSharedPreferences("usage", Context.MODE_PRIVATE)
		this.backupSharedPreferences =
			this.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)

		XLog.i("Loading private shared preferences: ${this.sharedPreferences.all}")
		XLog.i("Loading backup shared preferences: ${this.backupSharedPreferences.all}")

		this.restoreOnClose = this.backupSharedPreferences.getBoolean("restoreOnClose", false)
		this.vertical = this.backupSharedPreferences.getBoolean("vertical", false)
		this.scroll = this.backupSharedPreferences.getBoolean("scroll", false)
		this.vibrate = this.backupSharedPreferences.getBoolean("vibrate", true)
		this.insensitiveSort = this.backupSharedPreferences.getBoolean("insensitiveSort", false)
		this.isPngFallback = this.backupSharedPreferences.getBoolean("isPngFallback", true)

		this.iconsPerX = this.backupSharedPreferences.getInt("iconsPerX", 3)
		this.totalIconPadding =
			(resources.getDimension(R.dimen.sticker_padding) * 2 * (this.iconsPerX + 1)).toInt()
		//  Constants
		this.internalDir = File(filesDir, "stickers")
		this.iconSize =
			(
				if (this.vertical) {
					(resources.displayMetrics.widthPixels - this.totalIconPadding) / this.iconsPerX.toFloat()
				} else {
					(this.backupSharedPreferences.getInt("iconSize", 80) * scale)
				}
				).toInt()
		this.toaster = Toaster(baseContext)
		loadPacks()
		this.activePack = this.sharedPreferences.getString("activePack", "").toString()
		//  Caches
		this.sharedPreferences.getString("recentCache", "")?.let {
			this.recentCache.fromSharedPref(it)
		}
		this.sharedPreferences.getString("compatCache", "")?.let {
			this.compatCache.fromSharedPref(it)
		}
		window.window?.navigationBarColor = getColor(R.color.bg)
	}

	/**
	 * When the keyboard is first drawn...
	 * - inflate keyboardLayout
	 * - set the keyboard height
	 * - create pack icons
	 *
	 * @return View keyboardLayout
	 */
	override fun onCreateInputView(): View {
		val keyboardLayout = View.inflate(baseContext, R.layout.keyboard_layout, null)
		gestureDetector = GestureDetector(baseContext, GestureListener())

		this.keyboardRoot = keyboardLayout.findViewById(R.id.keyboardRoot)
		this.packsList = keyboardLayout.findViewById(R.id.packsList)
		this.packContent = keyboardLayout.findViewById(R.id.packContent)
		this.keyboardHeight =
			if (this.vertical) {
				800
			} else {
				this.iconSize * this.iconsPerX + this.totalIconPadding
			}
		this.packContent.layoutParams?.height = this.keyboardHeight
		this.fullIconSize =
			(
				min(
					resources.displayMetrics.widthPixels,
					this.keyboardHeight -
						resources.getDimensionPixelOffset(R.dimen.text_size_body) * 2,
				) * 0.95
				)
				.toInt()
		createPackIcons()
		return keyboardLayout
	}

	/**
	 * Disable full-screen mode as content will likely be hidden by the IME.
	 *
	 * @return Boolean false
	 */
	/** Pick up a re-import done while the keyboard was alive (app button or ReloadReceiver). */
	override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
		super.onStartInputView(info, restarting)
		if (this.sharedPreferences.getLong("importedAt", 0) != this.packsImportedAt) {
			loadPacks()
			createPackIcons()
		}
	}

	override fun onEvaluateFullscreenMode(): Boolean {
		return false
	}

	/**
	 * When entering some input field update the list of supported-mimes
	 *
	 * @param info
	 * @param restarting
	 */
	override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
		this.typedKeyword = null
		this.stickerSender = StickerSender(
			this.baseContext,
			this.toaster,
			this.internalDir,
			this.currentInputConnection,
			this.currentInputEditorInfo,
			this.compatCache,
			this.imageLoader,
			this.isPngFallback,
		)
	}

	/** When leaving some input field update the caches */
	override fun onFinishInput() {
		XLog.i("Updating sharedPreferences based on use, and closing...")
		val editor = this.sharedPreferences.edit()
		editor.putString("recentCache", this.recentCache.toSharedPref())
		editor.putString("compatCache", this.compatCache.toSharedPref())
		editor.putString("activePack", this.activePack)
		editor.apply()
		super.onFinishInput()
		if (restoreOnClose) {
			closeKeyboard()
		}
	}

	/**
	 * Swap the pack layout every time a pack is selected. If already cached use that otherwise
	 * create the pack layout
	 *
	 * @param packName String
	 */
	private fun switchPackLayout(packName: String) {
		XLog.i("Switching pack to '$packName'")
		this.activePack = packName
		for (packCard in this.packsList) {
			val packButton = packCard.findViewById<ImageButton>(R.id.stickerButton)
			if (packButton.tag == packName) {
				(packButton as ImageButton).setColorFilter(getColor(R.color.accent_a))
			} else {
				(packButton as ImageButton).setColorFilter(getColor(R.color.transparent))
			}
		}

		val stickers: Array<File>
		if (packName == "__recentSticker__") {
			stickers = this.recentCache.toFiles().reversedArray()
		} else {
			// most-sent first; sortedByDescending is stable, so ties keep file-name order
			stickers = loadedPacks[packName]?.stickerList?.sortedByDescending { uses(it) }?.toTypedArray() ?: return
		}
		val recyclerView = RecyclerView(this)
		val adapter = StickerPackAdapter(
			iconSize,
			stickers,
			this,
			gestureDetector,
			this.vibrate
		)
		val layoutManager = GridLayoutManager(
			this,
			iconsPerX,
			if (vertical) RecyclerView.VERTICAL else RecyclerView.HORIZONTAL,
			false,
		)
		recyclerView.layoutManager = layoutManager
		recyclerView.adapter = adapter
		packContent.removeAllViewsInLayout()
		packContent.addView(recyclerView)
	}

	/**
	 * Set the current tab to the search page/ view
	 */
	private fun searchView() {
		XLog.i("Switching to search")
		for (packCard in this.packsList) {
			val packButton = packCard.findViewById<ImageButton>(R.id.stickerButton)
			if (packButton.tag == "__search__") {
				(packButton as ImageButton).setColorFilter(getColor(R.color.accent_a))
			} else {
				(packButton as ImageButton).setColorFilter(getColor(R.color.transparent))
			}
		}

		qwertyWidth = (resources.displayMetrics.widthPixels / 10.4).toInt()

		val qwertyLayout = layoutInflater.inflate(R.layout.qwerty_layout, packContent, false)
		val searchText = qwertyLayout.findViewById<TextView>(R.id.search_text)
		val searchResults = qwertyLayout.findViewById<LinearLayout>(R.id.search_results)

		val searchResultsHeight =
			packContent.layoutParams.height -
				(
					resources.getDimension(R.dimen.qwerty_row_height) +
						resources.getDimension(R.dimen.qwerty_row_height) * 4
					)

		searchResults.layoutParams.height = searchResultsHeight.toInt()

		fun searchStickers(query: String): List<File> {
			return this.allStickers.filter { it.name.contains(query, ignoreCase = true) }
		}

		fun updateSearchResults(stickers: List<File>) {
			val recyclerView = RecyclerView(baseContext)
			val adapter = StickerPackAdapter(
				(searchResultsHeight * 0.9).toInt(),
				stickers.take(128).toTypedArray(),
				this,
				gestureDetector,
				this.vibrate,
			)
			val layoutManager = GridLayoutManager(
				baseContext,
				1,
				RecyclerView.HORIZONTAL,
				false,
			)
			recyclerView.layoutManager = layoutManager
			recyclerView.adapter = adapter
			searchResults.removeAllViewsInLayout()
			searchResults.addView(recyclerView)
		}

		fun searchAppend(char: String) {
			searchText.append(char)
			val query = searchText.text.toString()
			updateSearchResults(searchStickers(query))
		}

		fun searchBack(char: String) {
			if (searchText.text.isNotEmpty()) {
				val newText = searchText.text.substring(0, searchText.text.length - 1)
				searchText.text = newText
			}
			val query = searchText.text.toString()
			updateSearchResults(searchStickers(query))
		}

		fun searchClear(char: String) {
			searchText.text = ""
			searchResults.removeAllViews()
		}

		// The keyboard has no Chinese input, so Chinese keywords come from the clipboard
		fun searchPaste(char: String) {
			val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
			val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
			if (text.isNullOrEmpty()) {
				toaster.toast("剪贴板是空的")
				return
			}
			searchText.append(text.take(20))
			updateSearchResults(searchStickers(searchText.text.toString()))
		}

		fun searchOnline(char: String) {
			val query = searchText.text.toString().trim()
			lastQuery = query
			if (query.isEmpty()) return
			val sources = OnlineSearch.loadSources(backupSharedPreferences).filter { it.enabled }
			if (sources.isEmpty()) {
				toaster.toast("没有启用的在线来源，去表情键盘的设置里添加")
				return
			}
			toaster.toast("正在搜索：$query")
			CoroutineScope(Dispatchers.IO).launch {
				val files = try {
					OnlineSearch.search(this@ImageKeyboard, query, sources, File(internalDir, "__online__"))
				} catch (e: Exception) {
					XLog.e("Online search failed", e)
					null
				}
				withContext(Dispatchers.Main) {
					when {
						files == null -> toaster.toast("搜索失败，检查网络")
						files.isEmpty() -> toaster.toast("没有搜到：$query")
						else -> updateSearchResults(files)
					}
				}
			}
		}

		fun addKey(
			char: String,
			secondaryChar: String,
			tap: (String) -> Unit = ::searchAppend,
			longTap: (String) -> Unit = ::searchAppend,
		): RelativeLayout {
			val buttonView = layoutInflater.inflate(R.layout.qwerty_key, null, false)
			val button = buttonView.findViewById<RelativeLayout>(R.id.btn)
			val layoutParams =
				LinearLayout.LayoutParams(qwertyWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
			button.layoutParams = layoutParams
			button.layoutParams.width = qwertyWidth
			button.tag = arrayOf(char.lowercase(), secondaryChar)

			val pText = buttonView.findViewById<TextView>(R.id.primaryText)
			pText.text = char
			val sText = buttonView.findViewById<TextView>(R.id.secondaryText)
			sText.text = secondaryChar
			button.setOnClickListener {
				if (this.vibrate && SDK_INT >= Build.VERSION_CODES.O_MR1) {
					it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_PRESS)
				}
				tap((it.tag as Array<String>)[0])
			}
			button.setOnLongClickListener {
				longTap((it.tag as Array<String>)[1])
				return@setOnLongClickListener true
			}
			return button
		}

		fun addRow(row: LinearLayout, chars: List<String>, secondaryChars: List<String>) {
			for ((index, key) in chars.withIndex()) {
				val button = addKey(key, secondaryChars[index])
				row.addView(button)
			}
		}

		val row1 = qwertyLayout.findViewById<LinearLayout>(R.id.qwerty_row_1)
		addRow(row1, "QWERTYUIOP".map { it.toString() }, "1234567890".map { it.toString() })
		val row2 = qwertyLayout.findViewById<LinearLayout>(R.id.qwerty_row_2)
		addRow(row2, "ASDFGHJKL".map { it.toString() }, "@#£_&-+()".map { it.toString() })
		val row3 = qwertyLayout.findViewById<LinearLayout>(R.id.qwerty_row_3)
		addRow(row3, "ZXCVBNM".map { it.toString() }, "*\"':;!?".map { it.toString() })
		val row4 = qwertyLayout.findViewById<LinearLayout>(R.id.qwerty_row_4)

		val backspace = addKey("←", "", ::searchBack, ::searchClear)
		backspace.layoutParams.width = qwertyWidth * 2
		row3.addView(backspace)

		val paste = addKey("粘贴", "", ::searchPaste, ::searchPaste)
		paste.layoutParams.width = qwertyWidth * 2
		row4.addView(paste)

		val spacebar = addKey(" ", " ")
		spacebar.layoutParams.width = qwertyWidth * 4
		row4.addView(spacebar)

		val online = addKey("在线搜", "", ::searchOnline, ::searchOnline)
		online.layoutParams.width = qwertyWidth * 3
		row4.addView(online)

		packContent.removeAllViewsInLayout()
		packContent.addView(qwertyLayout)

		// Chinese keyword: type it in the chat box with the previous IME, then open search.
		// Only a short field is taken whole, so a long draft is never used or deleted.
		val before = currentInputConnection?.getTextBeforeCursor(21, 0)?.toString()
		if (!before.isNullOrBlank() && before.length <= 20) {
			this.typedKeyword = before
			searchText.text = before.trim()
			searchOnline("")
		}
	}

	/**
	 * Adds a pack button to the packsList/ tab bar.
	 *
	 * @param tag The pack name associated with the pack button.
	 * @return The ImageButton representing the added pack button.
	 */
	private fun addPackButton(tag: String, label: String): ImageButton {
		val packCard = layoutInflater.inflate(R.layout.pack_card, this.packsList, false)
		packCard.findViewById<TextView>(R.id.packLabel).text = label
		val packButton = packCard.findViewById<ImageButton>(R.id.stickerButton)
		packButton.tag = tag
		packButton.setOnClickListener { switchPackLayout(it?.tag as String) }
		this.packsList.addView(packCard)
		return packButton
	}

	/** Read the packs in internalDir into loadedPacks / allStickers */
	private fun loadPacks() {
		this.packsImportedAt = this.sharedPreferences.getLong("importedAt", 0)
		this.loadedPacks = HashMap()
		this.allStickers = listOf()
		val packs =
			this.internalDir.listFiles { obj: File ->
				obj.isDirectory && !obj.name.startsWith("__") // __compatSticker__, __online__
			}
				?: arrayOf()
		for (file in packs) {
			val pack = StickerPack(file)
			if (pack.stickerList.isNotEmpty()) {
				this.loadedPacks[file.name] = pack
			}
			this.allStickers += pack.stickerList
		}
		XLog.i("Loaded all packs: [${this.loadedPacks.keys.joinToString(", ")}]")
	}

	/** Create the pack icons (image buttons) that when tapped switch the pack (switchPackLayout) */
	private fun createPackIcons(switch: Boolean = true) {
		this.packsList.removeAllViewsInLayout()
		// Back button
		if (this.backupSharedPreferences.getBoolean("showBackButton", true)) {
			val backButton = addPackButton("__back__", "返回")
			backButton.load(getDrawable(R.drawable.arrow_back_circle))
			backButton.setOnClickListener {
				closeKeyboard()
			}
		}

		// Search
		if (this.backupSharedPreferences.getBoolean("showSearchButton", true)) {
			val searchButton = addPackButton("__search__", "搜索")
			searchButton.load(getDrawable(R.drawable.search_circle))
			searchButton.setOnClickListener {
				searchView()
			}
		}
		// Recent
		val recentPackName = "__recentSticker__"
		val recentButton = addPackButton(recentPackName, "最近")
		recentButton.load(getDrawable(R.drawable.time))
		recentButton.setOnClickListener { switchPackLayout(recentPackName) }
		// Packs
		// most-used packs first (sum over the stickers they hold now), then by name
		val byName: Comparator<String> = if (this.insensitiveSort) String.CASE_INSENSITIVE_ORDER else naturalOrder()
		this.packOrder = this.loadedPacks.keys.sortedWith(
			compareByDescending<String> { p -> this.loadedPacks[p]?.stickerList?.sumOf { uses(it) } ?: 0 }.then(byName),
		)
		val sortedPackNames = this.packOrder.toTypedArray()

		for (sortedPackName in sortedPackNames) {
			val packButton = addPackButton(sortedPackName, this.loadedPacks[sortedPackName]?.label ?: sortedPackName)
			packButton.load(this.loadedPacks[sortedPackName]?.thumbSticker)
			packButton.setOnClickListener { switchPackLayout(sortedPackName) }
		}

		val targetPack =
			if (activePack in sortedPackNames + recentPackName) activePack else sortedPackNames.firstOrNull()

		if (switch && sortedPackNames.isNotEmpty()) {
			targetPack?.let { switchPackLayout(it) }
		}
	}

	private fun closeKeyboard() {
		if (SDK_INT >= 28) {
			this.switchToPreviousInputMethod()
		} else {
			(
				baseContext.getSystemService(INPUT_METHOD_SERVICE) as
					InputMethodManager
				).showInputMethodPicker()
		}
	}

	/**
	 * onStickerClicked
	 *
	 * When a sticker is tapped/ clicked. Update the cache and send the sticker
	 *
	 *  @param sticker: File
	 */
	override fun onStickerClicked(sticker: File) {
		val keyword = this.typedKeyword
		if (keyword != null && sticker.parentFile?.name == "__online__") {
			val ic = currentInputConnection
			if (ic?.getTextBeforeCursor(keyword.length, 0)?.toString() == keyword) {
				ic.deleteSurroundingText(keyword.length, 0)
			}
			this.typedKeyword = null
		}
		this.recentCache.add(sticker.path)
		if (sticker.parentFile?.name?.startsWith("__") != true) { // not online/compat temp files
			this.usage.edit().putInt(sticker.name, uses(sticker) + 1).apply()
		}
		this.stickerSender.sendSticker(sticker)
	}

	private fun uses(sticker: File): Int = this.usage.getInt(sticker.name, 0)

	/**
	 * onStickerLongClicked
	 *
	 * When a sticker is long tapped/ clicked. Attach a new view to see an enlarged version of the sticker
	 *
	 *  @param sticker: File
	 */
	override fun onStickerLongClicked(sticker: File) {
		val fullStickerLayout =
			layoutInflater.inflate(R.layout.sticker_preview, this.keyboardRoot, false) as
				RelativeLayout
		// Set dimens + load image
		fullStickerLayout.layoutParams.height =
			this.keyboardHeight +
				(
					resources.getDimension(R.dimen.pack_dimens) +
						resources.getDimension(R.dimen.sticker_padding) * 4
					).toInt()
		val fSticker = fullStickerLayout.findViewById<ImageButton>(R.id.stickerButton)
		val iconSize = this.fullIconSize - dp(52) // room for the action row
		fSticker.layoutParams.height = iconSize
		fSticker.layoutParams.width = iconSize
		fSticker.load(sticker)
		val fText = fullStickerLayout.findViewById<TextView>(R.id.stickerInfo)
		val stickerName = trimString(sticker.name)
		val packName = trimString(sticker.parent?.split('/')?.last())
		fText.text = getString(R.string.sticker_pack_info, stickerName, packName)

		// Tap to exit popup
		fullStickerLayout.setOnClickListener { this.keyboardRoot.removeView(it) }
		fSticker.setOnClickListener { this.keyboardRoot.removeView(fullStickerLayout) }
		stickerActions(sticker, fullStickerLayout, fullStickerLayout.findViewById(R.id.previewActions))
		this.keyboardRoot.addView(fullStickerLayout)
	}

	private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

	/** Buttons under the enlarged sticker: delete / move to pack, or save an online result to a pack. */
	private fun stickerActions(sticker: File, preview: View, row: LinearLayout) {
		val online = sticker.parentFile?.name == "__online__"
		val close = { this.keyboardRoot.removeView(preview) }
		fun button(text: String, onClick: (TextView) -> Unit) {
			val b = TextView(this).apply {
				this.text = text
				textSize = 16f
				setTextColor(getColor(R.color.fg))
				setBackgroundResource(R.drawable.qwerty_key)
				setPadding(dp(16), dp(8), dp(16), dp(8))
				setOnClickListener { onClick(this) }
			}
			row.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
		}
		if (!online) {
			// two taps: the source file is deleted as well
			button("删除") {
				if (it.tag == null) {
					it.tag = true
					it.text = "再点一次删除"
				} else {
					close()
					deleteSticker(sticker)
				}
			}
		}
		button(if (online) "保存到…" else "移到…") {
			row.removeAllViews()
			val current = sticker.parentFile?.name
			// New collection name: typed in the chat box beforehand (same short-field rule as search)
			val ic = currentInputConnection
			val typed = ic?.getTextBeforeCursor(21, 0)?.toString()?.takeIf { it.isNotBlank() && it.length <= 20 }
			val typedPack = typed?.let { StickerFiles.packName(it) }
			val packs = (listOfNotNull(typedPack) + this.loadedPacks.keys.sorted() + "收藏" + listOfNotNull(StickerFiles.packName(lastQuery)))
				.distinct().filter { p -> p != current }
			for (p in packs) {
				button(this.loadedPacks[p]?.label ?: "新建：$p") {
					close()
					putSticker(sticker, p, move = !online)
					// the name was only typed to create the collection; don't leave it in the chat box
					if (p == typedPack && ic?.getTextBeforeCursor(typed.length, 0)?.toString() == typed) {
						ic.deleteSurroundingText(typed.length, 0)
					}
				}
			}
			if (typedPack == null) {
				button("新建…") { toaster.toast("先在输入框打上合集名，再长按表情点“移到…”") }
			}
		}
	}

	private fun putSticker(sticker: File, pack: String, move: Boolean) {
		val oldPack = sticker.parentFile?.name ?: return
		val dest = StickerFiles.putInPack(sticker, this.internalDir, pack, move)
		if (move) this.recentCache.remove(sticker.path)
		loadPacks()
		createPackIcons(switch = move) // saving from search keeps the results on screen
		toaster.toast(if (move) "已移到：$pack" else "已保存到：$pack")
		syncSource {
			StickerFiles.sourceAdd(this, it, pack, dest) &&
				(!move || StickerFiles.sourceDelete(this, it, oldPack, sticker.name))
		}
	}

	private fun deleteSticker(sticker: File) {
		val pack = sticker.parentFile?.name ?: return
		StickerFiles.delete(sticker)
		this.recentCache.remove(sticker.path)
		loadPacks()
		createPackIcons()
		toaster.toast("已删除")
		syncSource { StickerFiles.sourceDelete(this, it, pack, sticker.name) }
	}

	/** Apply the same change to the folder chosen in the app, so a later re-import keeps it. */
	private fun syncSource(op: (String) -> Boolean) {
		val tree = this.sharedPreferences.getString("stickerDirPath", null)
		CoroutineScope(Dispatchers.IO).launch {
			val ok = tree != null && op(tree)
			if (!ok) withContext(Dispatchers.Main) { toaster.toast("只改了键盘里的副本，原文件夹没有同步") }
		}
	}

	internal fun switchToPreviousPack() {
		// same order as the tab bar
		val sortedPackNames = this.packOrder
		// Find the index of the current active pack
		val currentIndex = sortedPackNames.indexOf(activePack)
		// Calculate the index of the previous pack, considering wrap-around
		val previousIndex = if (currentIndex > 0) currentIndex - 1 else sortedPackNames.size - 1
		val previousPack = sortedPackNames[previousIndex]
		switchPackLayout(previousPack)
	}

	internal fun switchToNextPack() {
		val sortedPackNames = this.packOrder
		val currentIndex = sortedPackNames.indexOf(activePack)
		val nextIndex = (currentIndex + 1) % sortedPackNames.size
		val nextPack = sortedPackNames[nextIndex]
		switchPackLayout(nextPack)
	}

	private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
		override fun onDown(e: MotionEvent): Boolean {
			return false
		}

		override fun onScroll(
			e1: MotionEvent?,
			e2: MotionEvent,
			velocityX: Float,
			velocityY: Float,
		): Boolean {
			val diffX = e2.x - (e1?.x ?: 0f)
			val diffY = e2.y - (e1?.y ?: 0f)

			if (
				scroll &&
				abs(if (vertical) diffX else diffY) > SWIPE_THRESHOLD &&
				abs(if (vertical) velocityX else velocityY) > SWIPE_VELOCITY_THRESHOLD
			) {
				if (diffX > 0) {
					// Swipe right
					switchToPreviousPack()
				} else {
					// Swipe left
					switchToNextPack()
				}
				return true
			}

			return false
		}
	}
}

/**
 * trimString
 *
 * for strings longer than 32 chars, trim to 32 chars and add ellipsis ...
 *
 *  @param str: String
 *  @return String
 */
fun trimString(str: String?): String {
	if (str == null) {
		return "null"
	}
	if (str.length > 32) {
		return str.substring(0, 32) + "..."
	}
	return str
}
