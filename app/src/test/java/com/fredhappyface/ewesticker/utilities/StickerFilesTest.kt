package com.fredhappyface.ewesticker.utilities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class StickerFilesTest {
	@Test
	fun packNameIsSafe() {
		assertEquals("无语", StickerFiles.packName(" 无 语 "))
		assertEquals("abc", StickerFiles.packName("../a/b\\c"))
		assertEquals("online", StickerFiles.packName("__online"))
		assertNull(StickerFiles.packName(" / "))
	}

	@Test
	fun moveCopyAndDelete() {
		val root = Files.createTempDirectory("st").toFile()
		val a = root.resolve("qq/a.gif").apply { parentFile.mkdirs(); writeText("1") }
		root.resolve("fav/a.gif").apply { parentFile.mkdirs(); writeText("old") }

		val moved = StickerFiles.putInPack(a, root, "fav", move = true)
		assertEquals("a-1.gif", moved.name) // name taken in target pack
		assertEquals("1", moved.readText())
		assertFalse(a.exists())
		assertFalse("empty pack folder removed", root.resolve("qq").exists())

		val copy = StickerFiles.putInPack(moved, root, "new", move = false)
		assertTrue(moved.exists() && copy.exists())
		assertEquals(moved, StickerFiles.putInPack(moved, root, "fav", move = true)) // same pack: no-op
		root.deleteRecursively()
	}
}
