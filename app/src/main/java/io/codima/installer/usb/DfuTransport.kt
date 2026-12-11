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

    fun uploadBootloader(
        session: UsbSession,
        imageBytes: ByteArray,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        log("uploading openiBoot (${imageBytes.size} bytes)")
        sendData(session, imageBytes, onProgress)
        session.controlOut(0x21, 1, 0, 0, null, 1000)
        session.controlOut(0x21, 8, 0, 0, null, 1000)
        runCatching {
            session.controlOut(0x21, 4, 0, 0, null, 1000)
        }.onFailure {
            log("DFU disconnected on boot trigger (normal if openiBoot started immediately)")
        }
        log("openiBoot uploaded, waiting for the console interface")
    }
}
