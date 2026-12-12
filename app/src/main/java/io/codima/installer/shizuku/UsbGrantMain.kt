package io.codima.installer.shizuku

import android.hardware.usb.UsbDevice
import android.os.IBinder
import android.os.Parcel
import android.os.UserHandle
import android.util.Base64

/**
 * Runs inside an `app_process` started as the shell user (uid 2000) by
 * [ShizukuController]. Shell holds MANAGE_USB, so the hidden IUsbManager
 * grant calls succeed without any Android permission dialog.
 */
object UsbGrantMain {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            if (args.size < 2) {
                println("ERR missing arguments")
                return
            }
            val device = runCatching {
                val raw = Base64.decode(args[0], Base64.DEFAULT)
                val parcel = Parcel.obtain()
                try {
                    parcel.unmarshall(raw, 0, raw.size)
                    parcel.setDataPosition(0)
                    UsbDevice.CREATOR.createFromParcel(parcel)
                } finally {
                    parcel.recycle()
                }
            }.getOrElse { t ->
                println("ERR device: ${t.message}")
                return
            }

            val uid = args[1].toInt()
            val user = UserHandle.getUserHandleForUid(uid)

            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "usb") as? IBinder
                ?: error("usb service unavailable")
            val manager = Class.forName("android.hardware.usb.IUsbManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: error("IUsbManager unavailable")

            var granted = grantPersistent(manager, device, uid, user)
            granted = grantTransient(manager, device, uid) || granted
            println(if (granted) "OK" else "FAIL")
        } catch (t: Throwable) {
            println("ERR ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun grantPersistent(
        manager: Any,
        device: UsbDevice,
        uid: Int,
        user: UserHandle,
    ): Boolean = runCatching {
        manager.javaClass.getMethod(
            "setDevicePersistentPermission",
            UsbDevice::class.java,
            Integer.TYPE,
            UserHandle::class.java,
            java.lang.Boolean.TYPE,
        ).invoke(manager, device, uid, user, true)
        true
    }.getOrDefault(false)

    private fun grantTransient(manager: Any, device: UsbDevice, uid: Int): Boolean = runCatching {
        manager.javaClass.getMethod(
            "grantDevicePermission",
            UsbDevice::class.java,
            Integer.TYPE,
        ).invoke(manager, device, uid)
        true
    }.getOrDefault(false)
}
