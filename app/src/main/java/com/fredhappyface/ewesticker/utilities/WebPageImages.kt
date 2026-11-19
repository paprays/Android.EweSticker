package com.fredhappyface.ewesticker.utilities

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import kotlin.coroutines.resume

/**
 * Open a page in an off-screen WebView, let its JavaScript run, and collect the image addresses of every <img>,
 * including lazy-load attributes (data-original, data-src, ...). Used for sources without an attribute name.
 * shortcut: no ad filtering beyond size; tiny images are dropped later by the download size check.
 */
object WebPageImages {
	private const val WIDTH = 1080
	private const val HEIGHT = 4000

	// Per <img>: lazy-load attributes (data-*) win over src, which then usually holds a placeholder.
	// An address shared by 3+ images is a placeholder and is dropped; site logos are skipped.
	private const val COLLECT_JS = """(function () {
  function abs(u) {
    if (!u) return null;
    u = u.split(/[\s,]/)[0];
    try { u = new URL(u, location.href).href; } catch (e) { return null; }
    return /^https?:/.test(u) && !/\.svg(\?|#|$)/i.test(u) ? u : null;
  }
  var picked = [], count = {};
  document.querySelectorAll('img').forEach(function (img) {
    var r = img.getBoundingClientRect();
    if (r.width > 0 && r.width < 40 && r.height > 0 && r.height < 40) return;
    if (img.closest('header,nav,[class*=logo],[id*=logo]') || /logo/i.test(img.className + ' ' + img.id + ' ' + (img.alt || '') + ' ' + img.src)) return;
    var lazy = [], plain = [];
    for (var i = 0; i < img.attributes.length; i++) {
      var a = img.attributes[i], u;
      if (!(/src|original|url|backup/i.test(a.name) || /\.(gif|jpe?g|png|webp)(\?|#|$)/i.test(a.value))) continue;
      if (!(u = abs(a.value))) continue;
      (/^data-/i.test(a.name) ? lazy : plain).push(u);
    }
    var u = (lazy.length ? lazy : plain)[0];
    if (u) { picked.push(u); count[u] = (count[u] || 0) + 1; }
  });
  var out = [], seen = {};
  picked.forEach(function (u) { if (count[u] < 3 && !seen[u]) { seen[u] = 1; out.push(u); } });
  return out.slice(0, 40);
})()"""

	@SuppressLint("SetJavaScriptEnabled")
	suspend fun fetch(context: Context, pageUrl: String): List<String> = withContext(Dispatchers.Main) {
		val webView = WebView(context)
		// View.postDelayed waits for a window attach that never comes for an off-screen WebView
		val handler = Handler(Looper.getMainLooper())
		try {
			webView.settings.javaScriptEnabled = true
			webView.settings.domStorageEnabled = true
			// we download the hits ourselves; skipping images in the page makes it load faster
			webView.settings.blockNetworkImage = true
			webView.measure(
				View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
				View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
			)
			webView.layout(0, 0, WIDTH, HEIGHT)
			withTimeout(20_000) {
				suspendCancellableCoroutine { cont ->
					var started = false
					webView.webViewClient = object : WebViewClient() {
						override fun onPageFinished(view: WebView, url: String?) {
							if (started) return
							started = true
							// give script-rendered results time to appear, then scroll to trigger lazy loading
							handler.postDelayed({
								view.evaluateJavascript("window.scrollTo(0, document.body.scrollHeight)", null)
								handler.postDelayed({
									view.evaluateJavascript(COLLECT_JS) { json ->
										val urls = runCatching {
											val arr = JSONArray(json)
											(0 until arr.length()).map { arr.getString(it) }
										}.getOrDefault(emptyList())
										if (cont.isActive) cont.resume(urls)
									}
								}, 800)
							}, 1500)
						}
					}
					webView.loadUrl(pageUrl)
				}
			}
		} finally {
			handler.removeCallbacksAndMessages(null)
			webView.stopLoading()
			webView.destroy()
		}
	}
}
