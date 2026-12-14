package com.fredhappyface.ewesticker.utilities

import java.io.ByteArrayOutputStream

/**
 * Nearest-neighbour upscaling of a GIF by an integer factor, done on the palette indices: palette,
 * transparency, disposal and delays stay exactly as they were, and no frame is re-quantized or
 * re-optimized (WeChat leaves stray dots on frames that a GIF optimizer made partly transparent).
 */
object GifScaler {
	/** Smallest longer side WeChat shows at a usable size; it does not scale stickers up itself */
	const val MIN_SIDE = 240

	/** Integer factor that brings the longer side up to at least [MIN_SIDE]; 1 when already large enough */
	fun factor(width: Int, height: Int): Int {
		val m = maxOf(width, height)
		return if (m <= 0 || m >= MIN_SIDE) 1 else (MIN_SIDE + m - 1) / m
	}

	/** Logical screen (canvas) width and height of a GIF */
	fun size(gif: ByteArray): Pair<Int, Int> {
		require(gif.size >= 10 && String(gif, 0, 4, Charsets.US_ASCII) == "GIF8") { "not a GIF" }
		return u16(gif, 6) to u16(gif, 8)
	}

	/** [gif] with the canvas and every frame scaled by [k]; throws IllegalArgumentException on a broken file */
	fun scale(gif: ByteArray, k: Int): ByteArray {
		val (w, h) = size(gif)
		require(k >= 1 && w * k <= 0xFFFF && h * k <= 0xFFFF) { "bad factor $k" }
		val out = ByteArrayOutputStream(gif.size * k * k)
		out.write(gif, 0, 6)
		putU16(out, w * k)
		putU16(out, h * k)
		out.write(gif, 10, 3) // packed, background index, aspect ratio
		var p = 13
		if (gif[10].toInt() and 0x80 != 0) p = copy(gif, p, 3 shl ((gif[10].toInt() and 7) + 1), out) // global palette
		while (true) {
			require(p < gif.size) { "truncated GIF" }
			when (gif[p].toInt() and 0xFF) {
				0x21 -> p = copySubBlocks(gif, copy(gif, p, 2, out), out) // extension: introducer, label, data
				0x2C -> p = scaleFrame(gif, p, k, out)
				0x3B -> { out.write(0x3B); return out.toByteArray() }
				else -> throw IllegalArgumentException("unknown GIF block at $p")
			}
		}
	}

	private fun scaleFrame(gif: ByteArray, start: Int, k: Int, out: ByteArrayOutputStream): Int {
		require(start + 10 < gif.size) { "truncated frame" }
		val x = u16(gif, start + 1)
		val y = u16(gif, start + 3)
		val w = u16(gif, start + 5)
		val h = u16(gif, start + 7)
		val packed = gif[start + 9].toInt() and 0xFF
		require(w.toLong() * h * k * k <= 16_000_000) { "frame too large" } // corrupt sizes must not OOM the keyboard
		out.write(0x2C)
		putU16(out, x * k)
		putU16(out, y * k)
		putU16(out, w * k)
		putU16(out, h * k)
		out.write(packed and 0x40.inv()) // written de-interlaced
		var p = start + 10
		if (packed and 0x80 != 0) p = copy(gif, p, 3 shl ((packed and 7) + 1), out) // local palette
		require(p < gif.size) { "truncated frame" }
		val minCode = gif[p++].toInt() and 0xFF
		require(minCode in 1..11) { "bad LZW code size $minCode" }
		val data = ByteArrayOutputStream()
		p = copySubBlocks(gif, p, data, keepLengths = false)
		var pixels = lzwDecode(data.toByteArray(), minCode, w * h)
		if (packed and 0x40 != 0) pixels = deinterlace(pixels, w, h)
		val big = ByteArray(w * k * h * k)
		for (row in 0 until h * k) {
			val src = (row / k) * w
			val dst = row * w * k
			for (col in 0 until w * k) big[dst + col] = pixels[src + col / k]
		}
		out.write(minCode)
		val enc = lzwEncode(big, minCode)
		var i = 0
		while (i < enc.size) {
			val n = minOf(255, enc.size - i)
			out.write(n)
			out.write(enc, i, n)
			i += n
		}
		out.write(0)
		return p
	}

	private fun deinterlace(px: ByteArray, w: Int, h: Int): ByteArray {
		val res = ByteArray(px.size)
		var src = 0
		for ((first, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
			for (row in first until h step step) {
				System.arraycopy(px, src * w, res, row * w, w)
				src++
			}
		}
		return res
	}

	/** GIF LZW: codes are packed LSB-first, the width grows up to 12 bits; missing pixels stay index 0 */
	internal fun lzwDecode(data: ByteArray, minCode: Int, count: Int): ByteArray {
		val out = ByteArray(count)
		val clear = 1 shl minCode
		val prefix = IntArray(4096)
		val suffix = ByteArray(4096)
		val first = ByteArray(4096)
		val len = IntArray(4096)
		for (i in 0 until clear) {
			suffix[i] = i.toByte(); first[i] = i.toByte(); len[i] = 1
		}
		var size = minCode + 1
		var next = clear + 2
		var prev = -1
		var buf = 0
		var bits = 0
		var pos = 0
		var op = 0
		while (op < count) {
			while (bits < size) {
				if (pos >= data.size) return out
				buf = buf or ((data[pos++].toInt() and 0xFF) shl bits)
				bits += 8
			}
			val code = buf and ((1 shl size) - 1)
			buf = buf ushr size
			bits -= size
			if (code == clear) {
				size = minCode + 1; next = clear + 2; prev = -1
				continue
			}
			if (code == clear + 1) break
			require(code <= next && (prev != -1 || code < clear)) { "bad LZW code $code" }
			if (prev != -1 && next < 4096) {
				// new entry: previous string + first char of this one (of itself when code == next)
				prefix[next] = prev
				first[next] = first[prev]
				suffix[next] = if (code == next) first[prev] else first[code]
				len[next] = len[prev] + 1
				next++
				if (next == 1 shl size && size < 12) size++
			} else {
				require(code < next) { "bad LZW code $code" }
			}
			var c = code
			for (i in len[code] - 1 downTo 0) {
				if (op + i < count) out[op + i] = suffix[c]
				c = prefix[c]
			}
			op += len[code]
			prev = code
		}
		return out
	}

	internal fun lzwEncode(px: ByteArray, minCode: Int): ByteArray {
		val out = ByteArrayOutputStream()
		val clear = 1 shl minCode
		val dict = HashMap<Int, Int>()
		var size = minCode + 1
		var next = clear + 2
		var buf = 0
		var bits = 0
		fun emit(code: Int) {
			buf = buf or (code shl bits)
			bits += size
			while (bits >= 8) {
				out.write(buf and 0xFF)
				buf = buf ushr 8
				bits -= 8
			}
		}
		emit(clear)
		if (px.isNotEmpty()) {
			var cur = px[0].toInt() and 0xFF
			for (i in 1 until px.size) {
				val c = px[i].toInt() and 0xFF
				val key = (cur shl 8) or c
				val found = dict[key]
				if (found != null) {
					cur = found
					continue
				}
				emit(cur)
				if (next < 4096) {
					dict[key] = next++
					// the decoder adds this entry one code later, so it widens when next passes 2^size
					if (next > (1 shl size) && size < 12) size++
				} else {
					emit(clear)
					dict.clear()
					size = minCode + 1
					next = clear + 2
				}
				cur = c
			}
			emit(cur)
		}
		emit(clear + 1)
		if (bits > 0) out.write(buf and 0xFF)
		return out.toByteArray()
	}

	private fun copy(b: ByteArray, p: Int, n: Int, out: ByteArrayOutputStream): Int {
		require(p + n <= b.size) { "truncated GIF" }
		out.write(b, p, n)
		return p + n
	}

	/** Sub-blocks up to and including the 0 terminator; [keepLengths] false joins just the data (LZW stream) */
	private fun copySubBlocks(b: ByteArray, start: Int, out: ByteArrayOutputStream, keepLengths: Boolean = true): Int {
		var p = start
		while (true) {
			require(p < b.size) { "truncated GIF" }
			val n = b[p].toInt() and 0xFF
			if (n == 0) {
				if (keepLengths) out.write(0)
				return p + 1
			}
			require(p + 1 + n <= b.size) { "truncated GIF" }
			if (keepLengths) out.write(n)
			out.write(b, p + 1, n)
			p += 1 + n
		}
	}

	private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)

	private fun putU16(out: ByteArrayOutputStream, v: Int) {
		out.write(v and 0xFF)
		out.write((v shr 8) and 0xFF)
	}
}
