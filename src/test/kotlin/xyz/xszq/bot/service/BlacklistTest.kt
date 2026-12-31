package xyz.xszq.bot.service

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlacklistTest {
    private val sampleUser = "0123456789abcdef0123456789abcdef"
    private val sampleGroup = "fedcba9876543210fedcba9876543210"

    @Test
    fun shouldValidateOpenId() {
        assertTrue(Blacklist.isValidOpenId(sampleUser))
        assertTrue(Blacklist.isValidOpenId(sampleUser.uppercase()))
        assertFalse(Blacklist.isValidOpenId("too-short"))
        assertFalse(Blacklist.isValidOpenId("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"))
    }

    @Test
    fun shouldPersistAndReloadFromFile() {
        val file = File.createTempFile("blacklist-test-", ".txt")
        file.delete()
        try {
            val first = Blacklist(file)
            first.load()
            assertFalse(first.isUserBlocked(sampleUser))
            assertFalse(first.isGroupBlocked(sampleGroup))

            assertTrue(first.blockUser(sampleUser))
            assertFalse(first.blockUser(sampleUser.uppercase()))
            assertTrue(first.blockGroup(sampleGroup))
            assertFalse(first.blockGroup(sampleGroup))

            val reloaded = Blacklist(file)
            reloaded.load()
            assertTrue(reloaded.isUserBlocked(sampleUser.uppercase()))
            assertTrue(reloaded.isGroupBlocked(sampleGroup.uppercase()))

            assertTrue(reloaded.unblockUser(sampleUser))
            assertFalse(reloaded.unblockUser(sampleUser))
            assertTrue(reloaded.unblockGroup(sampleGroup))

            val afterUnblock = Blacklist(file)
            afterUnblock.load()
            assertFalse(afterUnblock.isUserBlocked(sampleUser))
            assertFalse(afterUnblock.isGroupBlocked(sampleGroup))
            assertEquals("", file.readText().trim())
        } finally {
            file.delete()
        }
    }
}