package io.codima.installer.usb

object DfuTransport {
    const val MAX_PACKET = 0x800

    suspend fun acquireDfu(
        usbHost: UsbHostController,
        timeoutMs: Long = 60_000L,
    ): UsbSession {
        return usbHost.acquire(
            vid = UsbIds.APPLE_VID,
            pid = UsbIds.DFU_PID,
            timeoutMs = timeoutMs,
            pollIntervalMs = 250L,
            notFoundMessage = "No Apple TV in DFU mode (05ac:1227) found.\n" +
                "Put the Apple TV in DFU mode: unplug power, hold Menu + Play/Pause on the remote, " +
                "reconnect power, and keep holding for ~7 seconds until the LED flashes rapidly.",
        )
    }

    suspend fun waitForOpeniBoot(
        usbHost: UsbHostController,
        timeoutMs: Long = 60_000L,
    ): UsbSession {
        return usbHost.acquire(
            vid = UsbIds.OPENIBOOT_VID,
            pid = UsbIds.OPENIBOOT_PID,
            timeoutMs = timeoutMs,
            pollIntervalMs = 50L,
            permissionTimeoutMs = timeoutMs,
            notFoundMessage = "openiBoot did not enumerate (0525:1280). " +
                "The DFU upload may have failed, or the Apple TV is not an AppleTV2,1.",
        )
    }

    fun resetCounters(session: UsbSession) {
        session.controlOut(0x21, 4, 0, 0, null, 1000)
    }

    fun sendData(
        session: UsbSession,
        data: ByteArray,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        var index = 0
        val total = data.size
        while (index < total) {
            val amount = minOf(total - index, MAX_PACKET)
            val chunk = data.copyOfRange(index, index + amount)
            val ret = session.controlOut(0x21, 1, 0, 0, chunk, 5000)
            if (ret != amount) {
                throw CodimaException("short DFU write: $ret != $amount")
            }
            index += amount
            onProgress?.invoke(index, total)
        }
    }

    fun getData(session: UsbSession, amount: Int): ByteArray {
        val out = ByteArray(amount)
        var offset = 0
        var remaining = amount
        while (remaining > 0) {
            val part = minOf(remaining, MAX_PACKET)
            val chunk = session.controlIn(0xA1, 2, 0, 0, part, 5000)
            if (chunk.size != part) {
                throw CodimaException("short DFU read: ${chunk.size} != $part")
            }
            System.arraycopy(chunk, 0, out, offset, part)
            offset += part
            remaining -= part
        }
        return out
    }

    fun requestImageValidation(session: UsbSession, log: (String) -> Unit = {}) {
        session.controlOut(0x21, 1, 0, 0, null, 1000)
        repeat(3) {
            session.controlIn(0xA1, 3, 0, 0, 6, 1000)
        }
        session.resetPort(log)
    }

    /**
     * libirecovery-compatible SecureROM DFU image transfer. Apple DFU requires
     * a per-image hash trailer, GETSTATUS after each DNLOAD block, a final ZLP,
     * and a USB reset. Raw control transfers can be ACKed without booting image.
     */
    private fun sendDfuImage(
        session: UsbSession,
        image: ByteArray,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        require(image.isNotEmpty()) { "openiBoot image is empty" }
        val trailerPrefix = byteArrayOf(
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xac.toByte(), 0x05, 0x00, 0x01, 0x55, 0x46, 0x44, 0x10,
        )
        val crcTable = IntArray(256) { index ->
            var value = index
            repeat(8) {
                value = if ((value and 1) != 0) {
                    (value ushr 1) xor 0xEDB88320.toInt()
                } else value ushr 1
            }
            value
        }
        var hash = 0xFFFFFFFF.toInt()
        fun hashByte(value: Byte) {
            hash = crcTable[(hash xor (value.toInt() and 0xff)) and 0xff] xor (hash ushr 8)
        }

        val packetCount = (image.size + MAX_PACKET - 1) / MAX_PACKET
        val initialState = session.controlIn(0xA1, 5, 0, 0, 1, 5000)
        if (initialState.size != 1) throw CodimaException("Could not read initial DFU state")

        var offset = 0
        for (block in 0 until packetCount) {
            val length = minOf(MAX_PACKET, image.size - offset)
            for (i in 0 until length) hashByte(image[offset + i])

            val packet = if (block == packetCount - 1) {
                trailerPrefix.forEach(::hashByte)
                ByteArray(length + 16).also { out ->
                    System.arraycopy(image, offset, out, 0, length)
                    System.arraycopy(trailerPrefix, 0, out, length, trailerPrefix.size)
                    val hashOffset = length + trailerPrefix.size
                    out[hashOffset] = hash.toByte()
                    out[hashOffset + 1] = (hash ushr 8).toByte()
                    out[hashOffset + 2] = (hash ushr 16).toByte()
                    out[hashOffset + 3] = (hash ushr 24).toByte()
                }
            } else {
                image.copyOfRange(offset, offset + length)
            }

            val sent = session.controlOut(0x21, 1, block, 0, packet, 10_000)
            if (sent != packet.size) {
                throw CodimaException("DFU block $block short write: $sent != ${packet.size}")
            }

            var state = -1
            var attempts = 0
            while (attempts < 20) {
                val status = session.controlIn(0xA1, 3, 0, 0, 6, 5000)
                if (status.size != 6) throw CodimaException("Short DFU GETSTATUS response")
                state = status[4].toInt() and 0xff
                if (state == 5) break // DFU_DNLOAD_IDLE
                if (state == 10) throw CodimaException("SecureROM entered DFU_ERROR after block $block")
                attempts++
                Thread.sleep(100)
            }
            if (state != 5) {
                throw CodimaException("DFU did not return to DNLOAD_IDLE after block $block (state=$state)")
            }
            offset += length
            onProgress?.invoke(offset, image.size)
        }

        val zlp = session.controlOut(0x21, 1, packetCount, 0, null, 5000)
        if (zlp != 0) throw CodimaException("DFU final zero-length packet failed: $zlp")
        repeat(2) {
            val status = session.controlIn(0xA1, 3, 0, 0, 6, 5000)
            if (status.size != 6) throw CodimaException("Short DFU finalization status")
            if ((status[4].toInt() and 0xff) == 10) {
                throw CodimaException("SecureROM rejected the DFU image (DFU_ERROR)")
            }
        }
    }

    fun uploadBootloader(
        session: UsbSession,
        imageBytes: ByteArray,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        log("uploading openiBoot (${imageBytes.size} bytes) using SecureROM DFU protocol")
        sendDfuImage(session, imageBytes, onProgress)
        log("DFU image accepted; resetting Apple TV to execute openiBoot")
        val reset = session.resetPort(log)
        if (!reset) log("USB reset ioctl unavailable; waiting for device-side DFU detach")
        log("DFU transfer finalized; waiting for openiBoot USB re-enumeration (0525:1280)")
    }
}
