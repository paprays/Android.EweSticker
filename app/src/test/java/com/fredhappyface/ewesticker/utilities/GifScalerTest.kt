package com.fredhappyface.ewesticker.utilities

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class GifScalerTest {
	@Test
	fun factorReachesMinSide() {
		assertEquals(3, GifScaler.factor(101, 91))
		assertEquals(5, GifScaler.factor(50, 50))
		assertEquals(2, GifScaler.factor(120, 10))
		assertEquals(1, GifScaler.factor(240, 100))
		assertEquals(1, GifScaler.factor(0, 0))
	}

	@Test
	fun lzwRoundTripsAcrossTableResets() {
		val rnd = Random(1)
		for (minCode in listOf(2, 8)) {
			// noise fills the 4096-entry table several times; runs exercise the code == next case
			val px = ByteArray(200_000) { i -> (if (i % 7 < 3) 0 else rnd.nextInt(1 shl minCode)).toByte() }
			val enc = GifScaler.lzwEncode(px, minCode)
			assertArrayEquals(px, GifScaler.lzwDecode(enc, minCode, px.size))
		}
	}

	@Test
	fun scaledFramesMatchSourcePixels() {
		val w = 37
		val h = 21
		val rnd = Random(2)
		val frames = List(2) { ByteArray(w * h) { rnd.nextInt(256).toByte() } }
		for (interlaced in listOf(false, true)) {
			val k = 3
			val out = GifScaler.scale(gif(w, h, frames, interlaced), k)
			assertEquals(w * k to h * k, GifScaler.size(out))
			// output layout: 13 header + 768 palette, then per frame 8 GCE + 10 descriptor + LZW
			var p = 13 + 768
			for (src in frames) {
				assertArrayEquals(out.copyOfRange(p, p + 8), GCE)
				p += 8
				assertEquals(0x2C, out[p].toInt())
				assertEquals(0, out[p + 9].toInt() and 0x40) // written de-interlaced
				p += 10
				val minCode = out[p++].toInt()
				val data = ByteArrayOutputStream()
				while (out[p].toInt() != 0) {
					val n = out[p].toInt() and 0xFF
					data.write(out, p + 1, n)
					p += 1 + n
				}
				p++
				val big = GifScaler.lzwDecode(data.toByteArray(), minCode, w * k * h * k)
				for (y in 0 until h * k) for (x in 0 until w * k) {
					assertEquals(src[(y / k) * w + x / k], big[y * w * k + x])
				}
			}
			assertEquals(0x3B, out[p].toInt())
		}
	}

	/** 256-colour GIF; frame rows are stored in interlaced order when [interlaced] */
	private fun gif(w: Int, h: Int, frames: List<ByteArray>, interlaced: Boolean): ByteArray {
		val o = ByteArrayOutputStream()
		o.write("GIF89a".toByteArray())
		o.write(byteArrayOf(w.toByte(), 0, h.toByte(), 0, 0xF7.toByte(), 0, 0))
		o.write(ByteArray(768) { it.toByte() })
		for (f in frames) {
			o.write(GCE)
			o.write(byteArrayOf(0x2C, 0, 0, 0, 0, w.toByte(), 0, h.toByte(), 0, if (interlaced) 0x40 else 0))
			val rows = if (!interlaced) (0 until h).toList()
			else listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2).flatMap { (s, step) -> (s until h step step).toList() }
			val stored = rows.flatMap { r -> f.slice(r * w until (r + 1) * w) }.toByteArray()
			val enc = GifScaler.lzwEncode(stored, 8)
			o.write(8)
			enc.toList().chunked(255).forEach { o.write(it.size); o.write(it.toByteArray()) }
			o.write(0)
		}
		o.write(0x3B)
		return o.toByteArray()
	}

	private companion object {
		val GCE = byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0)
	}
}
