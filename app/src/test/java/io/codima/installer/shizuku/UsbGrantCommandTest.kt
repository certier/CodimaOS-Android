package io.codima.installer.shizuku

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbGrantCommandTest {
    @Test
    fun buildsAppProcessCommandWithClasspathBeforeParentDir() {
        val command = UsbGrantCommand.build(
            apkPath = "/data/app/io.codima.installer/base.apk",
            encodedDevice = "AAECAwQ=",
            uid = 10123,
        )

        assertEquals(
            "/system/bin/app_process " +
                "-Djava.class.path='/data/app/io.codima.installer/base.apk' " +
                "/system/bin --nice-name=codima-usbgrant " +
                "io.codima.installer.shizuku.UsbGrantMain 'AAECAwQ=' 10123 'io.codima.installer'",
            command,
        )
    }

    @Test
    fun escapesSingleQuotesInPaths() {
        val command = UsbGrantCommand.build(
            apkPath = "/data/app/it's here/base.apk",
            encodedDevice = "AA==",
            uid = 2000,
        )

        assertEquals(
            "/system/bin/app_process " +
                "-Djava.class.path='/data/app/it'\\''s here/base.apk' " +
                "/system/bin --nice-name=codima-usbgrant " +
                "io.codima.installer.shizuku.UsbGrantMain 'AA==' 2000 'io.codima.installer'",
            command,
        )
    }
}
