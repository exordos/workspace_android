package com.exordos.workspace.modules.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingShareMessageTest {
    @get:Rule val cache = TemporaryFolder()

    @Test
    fun startupCleanupRemovesAbandonedSharesAndKeepsActiveAndUnrelatedFiles() {
        val abandoned = cache.newFile("incoming-share-1234.part")
        val previousProcess = cache.newFile("incoming-share-older-process-1234.part")
        val otherCache = cache.newFile("other-feature.part")
        val otherSuffix = cache.newFile("incoming-share-1234.txt")
        val active = createIncomingShareStagingFile(cache.root)

        deleteAbandonedIncomingShareFiles(cache.root)

        assertFalse(abandoned.exists())
        assertFalse(previousProcess.exists())
        assertTrue(otherCache.isFile)
        assertTrue(otherSuffix.isFile)
        assertTrue(active.isFile)
    }

    @Test
    fun messageLimitIncludesAttachmentReferencesBeforeUpload() {
        val prefix = "[photo.png](urn:image:"
        val caption = "c".repeat(SHARE_TEXT_LIMIT - prefix.length - 36 - 1 - 2)
        assertTrue(sharedMarkdownFits(caption, listOf(prefix)))
        assertFalse(sharedMarkdownFits(caption + "x", listOf(prefix)))
        assertTrue(sharedMarkdownFits(" ".repeat(SHARE_TEXT_LIMIT), listOf(prefix)))
        assertTrue(sharedMarkdownFits("c".repeat(SHARE_TEXT_LIMIT), emptyList()))
    }
}
