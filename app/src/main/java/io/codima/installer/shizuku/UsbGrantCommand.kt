package io.codima.installer.shizuku

/**
 * Command line for the shell-UID USB grant helper.
 *
 * Kept free of Android imports so it can be unit tested on the host JVM.
 */
object UsbGrantCommand {
    const val MAIN_CLASS = "io.codima.installer.shizuku.UsbGrantMain"
    const val PROCESS_NAME = "codima-usbgrant"

    fun build(apkPath: String, encodedDevice: String, uid: Int): String {
        return "/system/bin/app_process " +
            "-Djava.class.path=${quote(apkPath)} " +
            "/system/bin --nice-name=$PROCESS_NAME " +
            "$MAIN_CLASS ${quote(encodedDevice)} $uid"
    }

    private fun quote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
