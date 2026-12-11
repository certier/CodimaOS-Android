package io.codima.installer.usb

object NativeUsb {
    val isLoaded: Boolean = try {
        System.loadLibrary("codimausb")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    @JvmStatic
    external fun nativeResetDevice(fd: Int): Int

    @JvmStatic
    external fun nativeClearHalt(fd: Int, endpoint: Int): Int
}
