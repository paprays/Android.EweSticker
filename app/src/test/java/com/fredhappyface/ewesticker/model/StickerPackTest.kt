package com.fredhappyface.ewesticker.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class StickerPackTest {
	@Test
	fun metadataFilesAreNotStickers() {
		val dir = Files.createTempDirectory("pack").toFile().resolve("joke").apply { mkdirs() }
		dir.resolve("b.gif").writeText("b")
		dir.resolve("a.png").writeText("a")
		dir.resolve(".nomedia").writeText("")

		var pack = StickerPack(dir)
		assertEquals(listOf("a.png", "b.gif"), pack.stickerList.map { it.name })
		assertEquals("joke", pack.label) // no .name -> folder name
		assertEquals("a.png", pack.thumbSticker.name) // no .cover -> first sticker

		dir.resolve(".name").writeText("  梗图 \nignored")
		dir.resolve(".cover").writeText("c")
		pack = StickerPack(dir)
		assertEquals(2, pack.stickerList.size)
		assertEquals("梗图", pack.label)
		assertEquals(".cover", pack.thumbSticker.name)
	}
}
