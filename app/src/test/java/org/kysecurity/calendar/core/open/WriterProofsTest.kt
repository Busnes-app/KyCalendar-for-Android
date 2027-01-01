package org.kysecurity.calendar.core.open

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.sync.WriteRequest

class WriterProofsTest {
    private val signing = MemorySigningKeys()
    private val writer = PhoneWriter("w.", MemoryRecordFile(), signing)
    private val session = HostedSession("https://c", "t1", "acc-1", "org", "user", proofBinding = "b1")
    private var shown: SignedIn? = SignedIn(session, "s1")
    private val proofs = WriterProofs(FakeCore(), { shown }, { writer }, { 9 })
    private fun proof() = proofs.proof(WriteRequest("PUT", "/p", null, null, "*", "body".toByteArray()))

    @Test
    fun `only the sign-in that made the key proves a write with it`() {
        assertNull(proof())
        val key = writer.make().also { writer.keep(it, "s1") }
        assertEquals("PUT /p by b1: body at 9, signed by ${key.name}", proof())
        shown = SignedIn(session, "s2")
        assertNull(proof())
        shown = SignedIn(HostedSession("https://c", "t1", "acc-1", "org", "user"), "s1")
        assertNull(proof())
        shown = null
        assertNull(proof())
        shown = SignedIn(session, "s1")
        signing.locked = true
        assertNull(proof())
        signing.locked = false
        writer.delete()
        assertNull(proof())
        assertEquals(emptySet<String>(), signing.names)
    }
}
