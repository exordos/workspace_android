package com.exordos.workspace.data

import com.exordos.workspace.modules.chatdialog.externalPlainText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.toLastMessageUIO
import org.junit.Assert.assertFalse
import org.junit.Test

class SecretFragmentTest {
    @Test
    fun previewsHidePrivateReferencesEvenIfDamaged() {
        val content = "Before [Secret](urn:secret:v1:bad) after"
        val row = MessageUIO("m", "", "", "s", "t", "u", "a", MessagePayloadUIO("markdown", content), false, emptyMap(), false)
        assertFalse(row.description().contains("urn:secret"))
        assertFalse(row.toLastMessageUIO().description().contains("urn:secret"))
    }

    @Test
    fun damagedAndUnknownReferencesStayInert() {
        for (ref in listOf("urn:secret:v2:stream:key:AAAA", "urn:secret:v1:bad", "URN:SECRET:abc")) {
            val text = "before [Secret]($ref) after"
            assertEquals("before [🔒] after", SecretFragments.redact(text))
            assertFalse(externalPlainText(text).contains(ref))
            assertTrue(SecretFragments.parts(text).none { it.secret != null })
        }
    }

    @Test
    fun generatedLabelsAreLiteralAndCountTowardTheMessageLimit() {
        val id = "1ed49772-e5bd-48c6-a9f9-66bbb11919d4"
        val quote = "[name:::tag:::](urn:quote:$id)\n\n"
        val suffix = "\r\n[report:::2026.pdf](urn:file:$id)\n\n"
        val draft = SecretFragments.Draft(listOf(SecretFragments.Block(":::private:::", quote)), suffix)
        val sealed = SecretFragments.encode(draft, id, id) { ByteArray(49) }
        assertTrue(sealed.startsWith(quote) && sealed.endsWith(suffix))
        assertEquals(1, SecretFragments.parts(sealed).count { it.secret != null })
        assertFalse(sealed.contains("private"))
        assertTrue(runCatching {
            SecretFragments.encode(draft.copy(attachments = "x".repeat(40_000)), id, id) { ByteArray(49) }
        }.isFailure)
        val split = SecretFragments.Draft(listOf(SecretFragments.Block(":::a", quote), SecretFragments.Block("b:::", quote)))
        assertFalse(split.valid)
    }

    @Test
    fun failClosedOnPartialOrOversizedDraft() {
        val id = "1ed49772-e5bd-48c6-a9f9-66bbb11919d4"
        for (bad in listOf(":::unfinished", "::::::", ":::  :::", ":::ok::: :::oops")) {
            assertFalse(SecretFragments.validDraft(bad))
            assertTrue(runCatching { SecretFragments.encode(bad, id, id) { error("must not encrypt") } }.isFailure)
        }
        assertTrue(runCatching { SecretFragments.encode(":::big:::", id, id) { ByteArray(30000) } }.isFailure)
        val text = SecretFragments.encode("public :::sample::: end", id, id) { ByteArray(49) { -1 } }
        assertTrue(text.startsWith("public [Секрет](urn:secret:v1:$id:$id:___"))
        assertFalse(text.contains("sample"))
        assertFalse(text.contains('='))
        assertTrue(SecretFragments.parts(text)[1].secret != null)
        assertTrue(SecretFragments.parts(text.replace(") end", "=) end"))[1].secret == null)
    }
}
