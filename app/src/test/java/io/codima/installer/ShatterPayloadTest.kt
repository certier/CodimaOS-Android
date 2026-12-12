package io.codima.installer

import io.codima.installer.usb.CodimaException
import io.codima.installer.usb.ShatterExploit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ShatterPayloadTest {
    @Test
    fun payloadMatchesPythonLayout() {
        val fakeShellcode = ByteArray(372) { (it and 0xFF).toByte() }
        val payload = ShatterExploit.generatePayload(fakeShellcode)

        // header (20) + data (44) + SHSH (12) + CERT (12) + shellcode (372) = 460
        assertEquals(20 + 44 + 24 + 372, payload.size)

        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { bb.get(it) }
        assertEquals("3gmI", String(magic))
        assertEquals(20 + 68, bb.int) // total Img3 header+tags length without appended shellcode
        assertEquals(68, bb.int)      // tags len = 44 + 24
        assertEquals(44, bb.int)      // data len = 40 + 4
        val ident = ByteArray(4).also { bb.get(it) }
        assertEquals("ssbi", String(ident))

        repeat(40) {
            assertEquals(0xF0.toByte(), bb.get())
        }
        assertEquals(0x8402F199.toInt(), bb.int)

        val shsh = ByteArray(4).also { bb.get(it) }
        assertEquals("HSHS", String(shsh))
        assertEquals(12, bb.int)
        assertEquals(0, bb.int)

        val cert = ByteArray(4).also { bb.get(it) }
        assertEquals("TREC", String(cert))
        assertEquals(12, bb.int)
        assertEquals(0, bb.int)

        val tail = ByteArray(372).also { bb.get(it) }
        assertArrayEquals(fakeShellcode, tail)
    }

    @Test
    fun validatesSerialStrings() {
        val valid = "CPID:8930 CPRV:20 CPFM:03 SCEP:02 BDID:10 ECID:00001234 SRTG:[iBoot-574.4]"
        ShatterExploit.checkDevice(valid)
        assertFalse(ShatterExploit.isPwned(valid))
        assertFalse(ShatterExploit.isPwned("$valid NOTPWND:[SHAtter]"))

        val pwned = "$valid PWND:[SHAtter]"
        assertTrue(ShatterExploit.isPwned(pwned))
        assertTrue(ShatterExploit.hasForeignPwnedMarker("$valid PWND:[limera1n]"))
        assertFalse(ShatterExploit.hasForeignPwnedMarker(pwned))
        assertFalse(
            ShatterExploit.hasForeignPwnedMarker("$valid NOTPWND:[limera1n]")
        )
    }

    @Test
    fun stableDeviceMatchExtractsEcIDCaseInsensitively() {
        val serial = "CPID:8930 BDID:10 ecid:00001234 SRTG:[iBoot-574.4]"
        assertEquals("ecid:00001234", ShatterExploit.stableDeviceMatch(serial))
    }

    @Test(expected = CodimaException::class)
    fun stableDeviceMatchRejectsMissingEcID() {
        ShatterExploit.stableDeviceMatch("CPID:8930 BDID:10 SRTG:[iBoot-574.4]")
    }

    @Test(expected = CodimaException::class)
    fun rejectsDifferentA4BoardId() {
        ShatterExploit.checkDevice(
            "CPID:8930 CPRV:20 SCEP:02 BDID:00 ECID:00001234 SRTG:[iBoot-574.4]"
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsCpidPrefixCollision() {
        ShatterExploit.checkDevice(
            "CPID:89300 CPRV:20 SCEP:02 BDID:10 ECID:00001234 SRTG:[iBoot-574.4]"
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsUnsupportedIbootRevision() {
        ShatterExploit.checkDevice(
            "CPID:8930 CPRV:20 SCEP:02 BDID:10 ECID:00001234 SRTG:[iBoot-574.5]"
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsNonA4Device() {
        ShatterExploit.checkDevice("CPID:8940 SRTG:[iBoot-838.3]")
    }
}
