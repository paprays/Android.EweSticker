package com.fredhappyface.ewesticker.utilities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CacheTest {
	@Test
	fun fullCacheEvictsOldestAndKeepsNew() {
		val c = Cache(2)
		assertNull(c.add("a"))
		assertNull(c.add("b"))
		assertEquals("a", c.add("c"))
		assertEquals("b\nc", c.toSharedPref())
		assertNull(c.add("b")) // re-adding moves it to the end
		assertEquals("c\nb", c.toSharedPref())
	}
}
