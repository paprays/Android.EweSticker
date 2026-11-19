package com.fredhappyface.ewesticker.utilities

import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineSearchTest {
	@Test
	fun parsesHtmlAttributes() {
		val html = """
			<img src="//static.doutupk.com/img/gif.png?33">
			<img src="https://img.doutupk.com/a/1_Ab.gif" data-backup="https://img.doutupk.com/a/1_Ab.gif" class="x">
			<img data-backup='https://img.doutupk.com/a/1_Ab.gif'>
			<img data-backup="https://img.doutupk.com/b/2.JPG">
			<img data-backup="">
			<img xdata-backup="https://no/3.gif">
		""".trimIndent()
		assertEquals(
			listOf("https://img.doutupk.com/a/1_Ab.gif", "https://img.doutupk.com/b/2.JPG"),
			OnlineSearch.parseImageUrls(html, "data-backup"),
		)
	}

	@Test
	fun parsesJsonKeys() {
		val json = """{"list":[{"thumbUrl":"https:\/\/i.example.com\/a.gif","x":1},{"thumbUrl": "https://i.example.com/b"}]}"""
		assertEquals(
			listOf("https://i.example.com/a.gif", "https://i.example.com/b"),
			OnlineSearch.parseImageUrls(json, "thumbUrl"),
		)
	}

	@Test
	fun detectsImageTypeFromBytes() {
		assertEquals("gif", OnlineSearch.detectExt("GIF89a".toByteArray()))
		assertEquals("jpg", OnlineSearch.detectExt(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
		assertEquals("png", OnlineSearch.detectExt(byteArrayOf(0x89.toByte()) + "PNG".toByteArray()))
		assertEquals("webp", OnlineSearch.detectExt("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()))
		assertEquals(null, OnlineSearch.detectExt("<html>".toByteArray()))
	}
}
