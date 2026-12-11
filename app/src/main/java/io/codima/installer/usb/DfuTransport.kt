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
                "The custom SHAtter boot request may have failed, or the Apple TV is not an AppleTV2,1.",
        )
    }

    fun resetCounters(session: UsbSession) {
        session.controlOut(0x21, 4, 0, 0, null, 1000)
    }

    /**
     * Upload an image using the Apple A4/SHAtter openiBoot boot sequence.
     *
     * This is deliberately NOT the generic libirecovery DFU image-download
     * flow. The matching CodimaOS Python installer and primepwn boot_iboot()
     * send every data chunk with wValue=0, then issue a zero-length DNLOAD,
     * the SHAtter custom boot request (0x21/8), and finally CLRSTATUS.
     */
    private fun sendOpeniBootImage(
        session: UsbSession,
        image: ByteArray,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        require(image.isNotEmpty()) { "openiBoot image is empty" }

        var offset = 0
        while (offset < image.size) {
            val amount = minOf(image.size - offset, MAX_PACKET)
            val chunk = image.copyOfRange(offset, offset + amount)

            // SHAtter/primepwn protocol: wValue remains zero for every chunk.
            val sent = session.controlOut(0x21, 1, 0, 0, chunk, 5000)
            if (sent != amount) {
                throw CodimaException(
                    "openiBoot DFU data write failed at offset $offset: $sent != $amount"
                )
            }

            offset += amount
            onProgress?.invoke(offset, image.size)
        }

        // End the download before asking the pwned SecureROM to execute it.
        val finishDownload = session.controlOut(0x21, 1, 0, 0, null, 1000)
        if (finishDownload < 0) {
            throw CodimaException("openiBoot DFU download finalization failed: $finishDownload")
        }

        // This custom request is the actual SHAtter-pwned boot trigger.
        val boot = session.controlOut(0x21, 8, 0, 0, null, 1000)
        if (boot < 0) {
            throw CodimaException("SHAtter custom openiBoot boot request failed: $boot")
        }

        // Match primepwn and the original CodimaOS installer cleanup.
        val clear = session.controlOut(0x21, 4, 0, 0, null, 1000)
        if (clear < 0) {
            throw CodimaException("DFU CLRSTATUS after openiBoot boot request failed: $clear")
        }
    }

    fun uploadBootloader(
        session: UsbSession,
        imageBytes: ByteArray,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        log("uploading openiBoot (${imageBytes.size} bytes) using Apple A4 SHAtter boot sequence")
        sendOpeniBootImage(session, imageBytes, onProgress)
        log("SHAtter openiBoot boot request sent; waiting for openiBoot USB re-enumeration (0525:1280)")
    }
}
