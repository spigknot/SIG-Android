package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Vacina R02-04: abertura transacional das sessões do Qualcomm.
 *
 * Se decoder ou joint falham ao abrir, o encoder já aberto é fechado
 * (rollback) e nada é publicado; o motor não fica com sessão parcial vazada
 * nem preso em estado "encoder presente, decoder ausente". */
class QualcommParakeetEngineTest {

    private class FakeSession(val name: String) : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    @Test
    fun decoderFails_encoderClosedNothingPublished() {
        val encoder = FakeSession("enc")
        var jointOpened = false
        try {
            transactionalQualcommSessions(
                openEncoder = { encoder },
                openDecoder = { throw IllegalStateException("decoder quebrou") },
                openJoint = { jointOpened = true; FakeSession("joint") }
            )
            fail("deveria ter lançado")
        } catch (expected: IllegalStateException) {
            assertEquals("decoder quebrou", expected.message)
        }
        assertTrue("encoder aberto deve ser fechado no rollback", encoder.closed)
        assertFalse(jointOpened)
    }

    @Test
    fun jointFails_encoderAndDecoderClosed() {
        val encoder = FakeSession("enc")
        val decoder = FakeSession("dec")
        try {
            transactionalQualcommSessions<FakeSession, FakeSession, FakeSession>(
                openEncoder = { encoder },
                openDecoder = { decoder },
                openJoint = { throw IllegalStateException("joint quebrou") }
            )
            fail("deveria ter lançado")
        } catch (expected: IllegalStateException) {
            assertEquals("joint quebrou", expected.message)
        }
        assertTrue(encoder.closed)
        assertTrue(decoder.closed)
    }

    @Test
    fun encoderFails_nothingElseOpened() {
        var decoderOpened = false
        var jointOpened = false
        try {
            transactionalQualcommSessions<FakeSession, FakeSession, FakeSession>(
                openEncoder = { throw IllegalStateException("encoder quebrou") },
                openDecoder = { decoderOpened = true; FakeSession("dec") },
                openJoint = { jointOpened = true; FakeSession("joint") }
            )
            fail("deveria ter lançado")
        } catch (expected: IllegalStateException) {
            assertEquals("encoder quebrou", expected.message)
        }
        assertFalse(decoderOpened)
        assertFalse(jointOpened)
    }

    @Test
    fun success_allPublishedNoneClosed_closeAllClosesEverything() {
        val encoder = FakeSession("enc")
        val decoder = FakeSession("dec")
        val joint = FakeSession("joint")
        val bundle = transactionalQualcommSessions(
            openEncoder = { encoder },
            openDecoder = { decoder },
            openJoint = { joint }
        )
        assertSame(encoder, bundle.encoder)
        assertSame(decoder, bundle.decoder)
        assertSame(joint, bundle.joint)
        assertFalse(encoder.closed)
        assertFalse(decoder.closed)
        assertFalse(joint.closed)
        bundle.closeAll()
        assertTrue(encoder.closed)
        assertTrue(decoder.closed)
        assertTrue(joint.closed)
    }
}
