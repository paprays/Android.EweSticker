package com.fredhappyface.ewesticker.model

import java.io.File

/** Helper class to provide pack-related information A "Pack" is informally represented as a File */
class StickerPack(packDir: File) {
	// dot-files are pack metadata (.cover, .name), not stickers
	private val stickers: Array<File>? =
		packDir.listFiles { obj: File -> obj.isFile && !obj.name.startsWith(".") }?.sortedArray()

	/** Get the pack name (name of the pack directory) */
	internal val name: String = packDir.name

	/** Display name: first line of .name if present, else the directory name */
	val label: String =
		File(packDir, ".name").takeIf { it.isFile }?.readText()?.lineSequence()?.firstOrNull()?.trim()
			?.ifEmpty { null } ?: name

	private val cover: File? = File(packDir, ".cover").takeIf { it.isFile }

	/**
	 * Note: When MainActivity copies files over, it filters out all non-supported files (i.e. any
	 * file that is not supported as well as directories). Because of this there is no extra filter
	 * in this function. The exception is the base directory, which is handled in the constructor.
	 *
	 * @return Array of Files corresponding to all stickers found in this pack
	 */
	val stickerList: Array<File>
		get() = this.stickers ?: arrayOf()

	/** Pack-nav thumbnail: the chosen .cover, else the first sticker */
	val thumbSticker: File
		get() = this.cover ?: this.stickers!![0]
}
