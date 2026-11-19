package com.fredhappyface.ewesticker.utilities

import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineSearchTest {
	@Test
	fun parsesDoutulaResults() {
		val html = """
			<img src="//static.doutupk.com/img/gif.png?33">
			<img src="https://img.doutupk.com/a/1_Ab.gif" data-backup="https://img.doutupk.com/a/1_Ab.gif" class="x">
			<img data-backup="https://img.doutupk.com/a/1_Ab.gif">
			<img data-backup="https://img.doutupk.com/b/2.JPG">
			<img data-backup="">
		""".trimIndent()
		assertEquals(
			listOf("https://img.doutupk.com/a/1_Ab.gif", "https://img.doutupk.com/b/2.JPG"),
			OnlineSearch.parseImageUrls(html),
		)
		assertEquals("1_ab.gif", OnlineSearch.fileNameFor("https://img.doutupk.com/a/1_Ab.gif"))
		assertEquals("a_b.jpg", OnlineSearch.fileNameFor("https://x/a b.JPG"))
	}
}
