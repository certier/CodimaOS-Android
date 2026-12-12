package io.codima.installer.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DfuTransportTest {
    @Test
    fun openiBootUsesAppleA4ShatterRequestSequence() {
        data class Transfer(
            val requestType: Int,
            val request: Int,
            val value: Int,
            val index: Int,
            val length: Int,
        )
        val calls = mutableListOf<Transfer>()
        val image = ByteArray(5) { it.toByte() }

        DfuTransport.uploadOpeniBootProtocol(image, controlOut = { type, request, value, index, data, _ ->
            calls += Transfer(type, request, value, index, data?.size ?: 0)
            data?.size ?: 0
        })

        assertEquals(
            listOf(
                Transfer(0x21, 1, 0, 0, 5),
                Transfer(0x21, 1, 0, 0, 0),
                Transfer(0x21, 8, 0, 0, 0),
                Transfer(0x21, 4, 0, 0, 0),
            ),
            calls,
        )
    }

    @Test
    fun openiBootSplitsImageInto2048ByteChunks() {
        val lengths = mutableListOf<Int>()
        val image = ByteArray(276_744)

        DfuTransport.uploadOpeniBootProtocol(image, controlOut = { type, request, value, index, data, _ ->
            assertEquals(0x21, type)
            assertTrue(request == 1 || request == 8 || request == 4)
            assertEquals(0, value)
            assertEquals(0, index)
            lengths += data?.size ?: 0
            data?.size ?: 0
        })

        assertEquals(139, lengths.size) // 136 data blocks + final DNLOAD + SHAtter boot + CLRSTATUS
        assertTrue(lengths.take(135).all { it == 2048 })
        assertEquals(264, lengths[135])
        assertEquals(0, lengths[136])
        assertEquals(0, lengths[137])
        assertEquals(0, lengths[138])
    }

    @Test(expected = CodimaException::class)
    fun openiBootRejectsShortDataTransfer() {
        DfuTransport.uploadOpeniBootProtocol(ByteArray(8), controlOut = { _, _, _, _, data, _ ->
            if (data == null) 0 else data.size - 1
        })
    }

    @Test(expected = CodimaException::class)
    fun openiBootStopsWhenFinalDnloadStalls() {
        DfuTransport.uploadOpeniBootProtocol(ByteArray(4), controlOut = { _, request, _, _, data, _ ->
            if (request == 1 && data == null) throw CodimaException("final DNLOAD STALL")
            data?.size ?: 0
        })
    }

    @Test(expected = CodimaException::class)
    fun openiBootDoesNotAbortWhenA4BootRequestStalls() {
        val requests = mutableListOf<Int>()
        DfuTransport.uploadOpeniBootProtocol(ByteArray(4), controlOut = { _, request, _, _, data, _ ->
            requests += request
            if (request == 8) throw CodimaException("boot request STALL")
            data?.size ?: 0
        })
        assertEquals(listOf(1, 1, 8), requests)
    }


    @Test
    fun shatterCounterResetUsesRequiredClassAbortRequest() {
        data class Transfer(
            val requestType: Int,
            val request: Int,
            val value: Int,
            val index: Int,
            val length: Int,
            val timeoutMs: Int,
        )
        val calls = mutableListOf<Transfer>()

        DfuTransport.resetCountersProtocol { type, request, value, index, data, timeout ->
            calls += Transfer(type, request, value, index, data?.size ?: 0, timeout)
            0
        }

        assertEquals(
            listOf(Transfer(0x21, 4, 0, 0, 0, 1000)),
            calls,
        )
    }

    @Test(expected = CodimaException::class)
    fun shatterStopsWhenCounterResetStalls() {
        DfuTransport.resetCountersProtocol { _, _, _, _, _, _ ->
            throw CodimaException("DFU_ABORT STALL")
        }
    }

    @Test(expected = CodimaException::class)
    fun shatterRejectsUnexpectedCounterResetLength() {
        DfuTransport.resetCountersProtocol { _, _, _, _, _, _ -> 1 }
    }

    @Test
    fun openiBootIgnoresOnlyBestEffortAbortFailure() {
        val requests = mutableListOf<Int>()
        DfuTransport.uploadOpeniBootProtocol(ByteArray(4), controlOut = { _, request, _, _, data, _ ->
            requests += request
            if (request == 4) throw CodimaException("DFU abort STALL")
            data?.size ?: 0
        })
        assertEquals(listOf(1, 1, 8, 4), requests)
    }
}
