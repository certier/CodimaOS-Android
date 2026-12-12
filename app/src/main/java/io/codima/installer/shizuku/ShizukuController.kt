package io.codima.installer.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess

enum class ShizukuState {
    UNAVAILABLE,
    PERMISSION_REQUIRED,
    READY,
}

object ShizukuController {
    const val PERMISSION_REQUEST_CODE = 1001

    val isAvailable: Boolean
        get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    val isGranted: Boolean
        get() = runCatching {
            isAvailable && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    val state: ShizukuState
        get() = when {
            !isAvailable -> ShizukuState.UNAVAILABLE
            isGranted -> ShizukuState.READY
            else -> ShizukuState.PERMISSION_REQUIRED
        }

    fun requestPermission(): Boolean = runCatching {
        Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
    }.isSuccess

    /**
     * Grants our app's UID access to [device] from a shell-UID process started
     * through Shizuku. Shell (uid 2000) holds MANAGE_USB, so this bypasses the
     * Android USB permission dialog. Requires the Shizuku API permission.
     */
    suspend fun grantUsbPermission(
        context: Context,
        device: UsbDevice,
        log: (String) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isGranted) {
            log("Shizuku permission is not granted")
            return@withContext false
        }

        val encoded = runCatching {
            val parcel = Parcel.obtain()
            try {
                device.writeToParcel(parcel, 0)
                Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)
            } finally {
                parcel.recycle()
            }
        }.getOrElse { t ->
            log("could not marshal USB device: ${t.message}")
            return@withContext false
        }

        val apkPath = context.applicationInfo.sourceDir.replace("'", "'\\''")
        val command = buildString {
            append("CLASSPATH='").append(apkPath).append("' ")
            append("app_process /system/bin --nice-name=codima-usbgrant ")
            append(UsbGrantMain::class.java.name).append(' ')
            append('\'').append(encoded).append('\'')
            append(' ').append(Process.myUid())
            append(' ').append(UserHandle.myUserId())
        }

        val process = runCatching { startShellProcess(command) }.getOrElse { t ->
            log("could not start Shizuku shell process: ${t.message}")
            return@withContext false
        }

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outReader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { stdout.appendLine(it) }
            }
        }.apply { isDaemon = true; start() }
        val errReader = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { stderr.appendLine(it) }
            }
        }.apply { isDaemon = true; start() }

        val deadline = System.currentTimeMillis() + 20_000L
        var finished = false
        while (System.currentTimeMillis() < deadline) {
            val exited = runCatching { process.exitValue(); true }.getOrDefault(false)
            if (exited) {
                finished = true
                break
            }
            delay(50L)
        }
        if (!finished) {
            runCatching { process.destroy() }
            log("Shizuku USB grant timed out")
            return@withContext false
        }
        outReader.join(1_000L)
        errReader.join(1_000L)

        val ok = stdout.contains("OK")
        val detail = stderr.trim().ifBlank { stdout.trim() }
        log(
            "Shizuku USB grant " + (if (ok) "succeeded" else "failed") +
                if (detail.isNotBlank()) " ($detail)" else ""
        )
        ok
    }

    private fun startShellProcess(command: String): ShizukuRemoteProcess {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        val result = method.invoke(
            null,
            arrayOf("/system/bin/sh", "-c", command),
            null,
            null,
        )
        return result as ShizukuRemoteProcess
    }
}
