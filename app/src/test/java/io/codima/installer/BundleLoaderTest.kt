package io.codima.installer

import io.codima.installer.bundle.BundleLoader
import io.codima.installer.usb.CodimaException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BundleLoaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    private fun buildSampleFiles(): Map<String, ByteArray> {
        val zimage = "KERNEL_DATA".toByteArray()
        val dtb = "DTB_DATA".toByteArray()
        val oib = "OPENIBOOT_STD".toByteArray()
        val oibDisp = "OPENIBOOT_DISPLAY".toByteArray()

        val manifest = """
            {
              "name": "CodimaOS",
              "version": "0.1.0",
              "device": "AppleTV2,1",
              "board": "k66ap",
              "soc": "S5L8930",
              "kernel": "zImage",
              "dtb": "s5l8930-apple-k66.dtb",
              "bootloader": "openiboot_appletv2g_0.3.bin",
              "bootloader_display": "openiboot_appletv2g_0.3_display.bin",
              "initramfs": "embedded",
              "files": {
                "zImage": "${sha256(zimage)}",
                "s5l8930-apple-k66.dtb": "${sha256(dtb)}",
                "openiboot_appletv2g_0.3.bin": "${sha256(oib)}",
                "openiboot_appletv2g_0.3_display.bin": "${sha256(oibDisp)}"
              }
            }
        """.trimIndent().toByteArray()

        return linkedMapOf(
            "./manifest.json" to manifest,
            "./zImage" to zimage,
            "./s5l8930-apple-k66.dtb" to dtb,
            "./openiboot_appletv2g_0.3.bin" to oib,
            "./openiboot_appletv2g_0.3_display.bin" to oibDisp,
        )
    }

    private fun makeTarBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            for ((name, data) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = data.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun makeTarWithEntryCount(count: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            repeat(count) { index ->
                val entry = TarArchiveEntry("entry-$index")
                entry.size = 0L
                tar.putArchiveEntry(entry)
                tar.closeArchiveEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun loadsTarXzBundleAndCombinesKernelDtb() {
        val tarBytes = makeTarBytes(buildSampleFiles())
        val xzBaos = ByteArrayOutputStream()
        XZOutputStream(xzBaos, LZMA2Options(1)).use { it.write(tarBytes) }

        val dest = File(tempFolder.root, "out-xz")
        val bundle = BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(xzBaos.toByteArray()),
            archiveName = "CodimaOS-atv2-0.1.0.tar.xz",
            destDir = dest,
            verifyChecksums = true,
        )

        assertEquals("CodimaOS", bundle.manifest.name)
        assertEquals("0.1.0", bundle.manifest.version)
        assertTrue(bundle.hasDisplayBootloader)
        assertArrayEquals("KERNEL_DATADTB_DATA".toByteArray(), bundle.resolveKernelBytes())
        assertArrayEquals("OPENIBOOT_DISPLAY".toByteArray(), bundle.resolveBootloaderFile(true).readBytes())
    }


    @Test(expected = CodimaException::class)
    fun rejectsUnverifiedStandardOpeniBootImageEvenWhenManifestChecksumsPass() {
        val tarBytes = makeTarBytes(buildSampleFiles())
        val dest = File(tempFolder.root, "out-untrusted-openiboot")
        val bundle = BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(tarBytes),
            archiveName = "CodimaOS-atv2-test.tar",
            destDir = dest,
            verifyChecksums = true,
        )
        bundle.resolveBootloaderFile(false)
    }

    @Test(expected = CodimaException::class)
    fun skipManifestChecksumsDoesNotSkipStandardOpeniBootPin() {
        val tarBytes = makeTarBytes(buildSampleFiles())
        val dest = File(tempFolder.root, "out-skip-checksum-openiboot")
        val bundle = BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(tarBytes),
            archiveName = "CodimaOS-atv2-custom.tar",
            destDir = dest,
            verifyChecksums = false,
        )
        // The standard openiBoot SHA-256/size safety pin is independent of
        // manifest checksums and must still reject this repacked fake image.
        bundle.resolveBootloaderFile(false)
    }

    @Test
    fun loadsTarGzInsideZipArtifact() {
        val tarBytes = makeTarBytes(buildSampleFiles())
        val gzBaos = ByteArrayOutputStream()
        GzipCompressorOutputStream(gzBaos).use { it.write(tarBytes) }

        val zipBaos = ByteArrayOutputStream()
        ZipOutputStream(zipBaos).use { zip ->
            zip.putNextEntry(ZipEntry("CodimaOS-atv2-0.1.0.tar.gz"))
            zip.write(gzBaos.toByteArray())
            zip.closeEntry()
        }

        val dest = File(tempFolder.root, "out-zip")
        val bundle = BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(zipBaos.toByteArray()),
            archiveName = "CodimaOS-atv2.zip",
            destDir = dest,
            verifyChecksums = true,
        )
        assertEquals("AppleTV2,1", bundle.manifest.device)
    }

    @Test(expected = CodimaException::class)
    fun rejectsArchiveWithTooManyEntries() {
        val tarBytes = makeTarWithEntryCount(BundleLoader.MAX_ARCHIVE_ENTRIES + 1)
        BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(tarBytes),
            archiveName = "too-many-entries.tar",
            destDir = File(tempFolder.root, "out-too-many-entries"),
            verifyChecksums = false,
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsTraversalPaths() {
        BundleLoader.sanitizeEntryPath("../evil.bin")
    }

    @Test(expected = CodimaException::class)
    fun rejectsChecksumMismatch() {
        val files = buildSampleFiles().toMutableMap()
        files["./zImage"] = "TAMPERED".toByteArray()
        val tarBytes = makeTarBytes(files)
        val xzBaos = ByteArrayOutputStream()
        XZOutputStream(xzBaos, LZMA2Options(1)).use { it.write(tarBytes) }

        BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(xzBaos.toByteArray()),
            archiveName = "bad.tar.xz",
            destDir = File(tempFolder.root, "out-bad"),
            verifyChecksums = true,
        )
    }

    @Test
    fun prefersCombinedZimageDtbWhenPresent() {
        val combined = "COMBINED_KERNEL_DTB".toByteArray()
        val files = buildSampleFiles().toMutableMap()
        files["./codima-zimage-dtb"] = combined
        val manifest = String(files["./manifest.json"]!!)
            .replace("\"files\": {", "\"files\": {\n                \"codima-zimage-dtb\": \"${sha256(combined)}\",")
        files["./manifest.json"] = manifest.toByteArray()
        val tarBytes = makeTarBytes(files)
        val xzBaos = ByteArrayOutputStream()
        XZOutputStream(xzBaos, LZMA2Options(1)).use { it.write(tarBytes) }

        val bundle = BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(xzBaos.toByteArray()),
            archiveName = "combined.tar.xz",
            destDir = File(tempFolder.root, "out-combined"),
            verifyChecksums = true,
        )
        assertArrayEquals(combined, bundle.resolveKernelBytes())
    }
    @Test(expected = CodimaException::class)
    fun rejectsBundleForDifferentDevice() {
        val files = buildSampleFiles().toMutableMap()
        val manifest = String(files["./manifest.json"]!!)
            .replace("\"device\": \"AppleTV2,1\"", "\"device\": \"AppleTV1,1\"")
            .toByteArray()
        files["./manifest.json"] = manifest
        val tarBytes = makeTarBytes(files)
        val gzBaos = ByteArrayOutputStream()
        GzipCompressorOutputStream(gzBaos).use { it.write(tarBytes) }

        BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(gzBaos.toByteArray()),
            archiveName = "wrong-device.tar.gz",
            destDir = File(tempFolder.root, "out-wrong-device"),
            verifyChecksums = false,
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsTraversalInManifestChecksumPath() {
        val files = buildSampleFiles().toMutableMap()
        val manifest = String(files["./manifest.json"]!!)
            .replace("\"zImage\":", "\"../zImage\":")
            .toByteArray()
        files["./manifest.json"] = manifest
        val tarBytes = makeTarBytes(files)
        val gzBaos = ByteArrayOutputStream()
        GzipCompressorOutputStream(gzBaos).use { it.write(tarBytes) }

        BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(gzBaos.toByteArray()),
            archiveName = "unsafe-manifest.tar.gz",
            destDir = File(tempFolder.root, "out-unsafe-manifest"),
            verifyChecksums = true,
        )
    }

    @Test(expected = CodimaException::class)
    fun rejectsTraversalInManifestAssetPathEvenWhenChecksumsAreSkipped() {
        val files = buildSampleFiles().toMutableMap()
        val manifest = String(files["./manifest.json"]!!)
            .replace("\"kernel\": \"zImage\"", "\"kernel\": \"../outside-kernel\"")
            .toByteArray()
        files["./manifest.json"] = manifest
        val tarBytes = makeTarBytes(files)
        val gzBaos = ByteArrayOutputStream()
        GzipCompressorOutputStream(gzBaos).use { it.write(tarBytes) }

        BundleLoader.loadFromStream(
            rawStream = ByteArrayInputStream(gzBaos.toByteArray()),
            archiveName = "unsafe-asset-path.tar.gz",
            destDir = File(tempFolder.root, "out-unsafe-asset-path"),
            verifyChecksums = false,
        )
    }

}
