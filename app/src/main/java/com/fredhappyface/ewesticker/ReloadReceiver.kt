package com.fredhappyface.ewesticker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import com.elvishew.xlog.XLog
import com.fredhappyface.ewesticker.utilities.StickerImporter
import com.fredhappyface.ewesticker.utilities.Toaster
import com.fredhappyface.ewesticker.utilities.startLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Re-import the sticker folder without opening the app, e.g. after editing it from a PC:
 *   adb shell am broadcast -n com.tencent.qqpinyin.ewesticker/com.fredhappyface.ewesticker.ReloadReceiver
 * Guarded by android.permission.DUMP in the manifest, so only adb shell / system can send it.
 */
class ReloadReceiver : BroadcastReceiver() {
	override fun onReceive(context: Context, intent: Intent) {
		startLogger(context.filesDir) // the process may have been started just for this broadcast
		val path = PreferenceManager.getDefaultSharedPreferences(context).getString("stickerDirPath", null)
		if (path == null) {
			resultCode = 1
			return
		}
		val pending = goAsync()
		CoroutineScope(Dispatchers.IO).launch {
			try {
				val n = StickerImporter(context.applicationContext, Toaster(context.applicationContext), null).importStickers(path)
				XLog.i("ReloadReceiver imported $n stickers")
				pending.resultCode = 0
				pending.resultData = n.toString()
			} catch (e: Exception) {
				XLog.e("ReloadReceiver failed", e)
				pending.resultCode = 2
			} finally {
				pending.finish()
			}
		}
	}
}
