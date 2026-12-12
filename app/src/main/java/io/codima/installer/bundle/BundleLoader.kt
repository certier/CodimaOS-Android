package io.codima.installer.bundle

import io.codima.installer.usb.CodimaException
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class BundleManifest(
    val name: String,
    val version: String,
    val device: String,
    val board: String,
    val soc: String,
    val kernel: String,
    val dtb: String,
    val bootloader: String,
    val bootloaderDisplay: String,
    val initramfs: String,
    val commit: String,
    val builtAt: String,
    val files: Map<String, String>,
)

class CodimaBundle(
    val root: File,
    val manifest: BundleManifest,
    val archiveName: String,
) {
    companion object {
        private const val OFFICIAL_OPENIBOOT_SIZE = 276_744L
        private const val OFFICIAL_OPENIBOOT_SHA256 =
            "3e6ddad1ab7b994eca74348c5e1194ab8b25806c22272b32fa16912ee1df1745"
    }
    private fun pick(vararg names: String): File? {
        for (name in names) {
            if (name.isBlank()) continue
            val base = root.canonicalFile
            val candidate = File(base, name).canonicalFile
            if (candidate.path.startsWith(base.path + File.separator) &&
                candidate.isFile && candidate.length() > 0L
            ) {
                return candidate
            }
        }
        return null
    }

    val hasDisplayBootloader: Boolean
        get() = pick(
            manifest.bootloaderDisplay,
            "openiboot_appletv2g_0.3_display.bin",
        ) != null

    val isSeparateInitramfs: Boolean
        get() = manifest.initramfs == "separate"

    fun resolveKernelBytes(): ByteArray {
        pick("codima-zimage-dtb")?.let { return it.readBytes() }
        val zimage = pick(manifest.kernel.ifBlank { "zImage" }, "zImage")
            ?: throw CodimaException("Bundle has no kernel (zImage / codima-zimage-dtb)")
        val dtb = pick(manifest.dtb, "s5l8930-apple-k66.dtb")
            ?: return zimage.readBytes()
        return zimage.readBytes() + dtb.readBytes()
    }

    fun resolveBootloaderFile(useDisplayBootloader: Boolean): File {
        if (useDisplayBootloader) {
            return pick(
                manifest.bootloaderDisplay,
                "openiboot_appletv2g_0.3_display.bin",
            ) ?: throw CodimaException(
                "This bundle does not include the experimental RGBOUT display bootloader."
            )
        }
        val loader = pick(
            manifest.bootloader,
            "openiboot_appletv2g_0.3.bin",
            "openiboot.bin",
        ) ?: throw CodimaException("Bundle has no openiBoot bootloader binary.")

        // Pin the standard AppleTV2,1 image to the upstream aTV2G release.
        // This remains mandatory even when manifest checksum verification is
        // skipped: a bad loader can leave the device in DFU after upload.
        val actualSha = BundleLoader.sha256Hex(loader)
        if (loader.length() != OFFICIAL_OPENIBOOT_SIZE ||
            !actualSha.equals(OFFICIAL_OPENIBOOT_SHA256, ignoreCase = true)
        ) {
            throw CodimaException(
                "The Apple TV 2 openiBoot image is not the verified upstream aTV2G 0.3 binary. " +
                    "Expected ${OFFICIAL_OPENIBOOT_SIZE} bytes / SHA-256 $OFFICIAL_OPENIBOOT_SHA256, " +
                    "got ${loader.length()} bytes / $actualSha. Re-download the original CodimaOS bundle."
            )
        }
        return loader
    }

    fun resolveInitrdBytes(): ByteArray {
        val initrd = pick("rootfs.cpio.gz")
            ?: throw CodimaException("Bundle has no rootfs.cpio.gz initramfs.")
        return initrd.readBytes()
    }
}

object BundleLoader {
    internal const val MAX_ARCHIVE_INPUT_BYTES = 256L * 1024L * 1024L
    internal const val MAX_TOTAL_EXTRACTED_BYTES = 512L * 1024L * 1024L
    internal const val MAX_SINGLE_FILE_BYTES = 256L * 1024L * 1024L
    internal const val MAX_ARCHIVE_ENTRIES = 4096
    private const val MAX_MANIFEST_BYTES = 2L * 1024L * 1024L

    private data class ExtractionBudget(
        var entries: Int = 0,
        var totalBytes: Long = 0L,
        val paths: MutableSet<String> = mutableSetOf(),
    )

    private val XZ_MAGIC = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
    private val GZ_MAGIC = byteArrayOf(0x1F, 0x8B.toByte())
    private val BZ2_MAGIC = byteArrayOf(0x42, 0x5A, 0x68)
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    fun loadFromStream(
        rawStream: InputStream,
        archiveName: String,
        destDir: File,
        verifyChecksums: Boolean = true,
        log: (String) -> Unit = {},
    ): CodimaBundle {
        val parent = destDir.absoluteFile.parentFile
            ?: throw CodimaException("Invalid bundle cache directory: ${destDir.absolutePath}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw CodimaException("Could not create bundle cache parent: ${parent.absolutePath}")
        }

        // Extract and validate into a staging directory. A bad or interrupted
        // selection must not destroy the previously loaded, working bundle.
        val stagingMarker = File.createTempFile("codima-bundle-stage-", ".tmp", parent)
        if (!stagingMarker.delete() || !stagingMarker.mkdirs()) {
            throw CodimaException("Could not create temporary bundle extraction directory")
        }
        val backup = File(parent, "${destDir.name}.previous-${System.nanoTime()}")
        try {
            extractArchive(rawStream, archiveName, stagingMarker, log)
            loadFromDirectory(stagingMarker, archiveName, verifyChecksums, log)

            val hadPrevious = destDir.exists()
            if (hadPrevious && !destDir.renameTo(backup)) {
                throw CodimaException("Could not safely replace the previous bundle cache")
            }
            if (!stagingMarker.renameTo(destDir)) {
                if (hadPrevious) backup.renameTo(destDir)
                throw CodimaException("Could not move the validated bundle into the cache")
            }
            if (hadPrevious) backup.deleteRecursively()
            return loadFromDirectory(destDir, archiveName, verifyChecksums, log)
        } catch (t: Throwable) {
            stagingMarker.deleteRecursively()
            if (backup.exists() && !destDir.exists()) backup.renameTo(destDir)
            throw t
        }
    }

    fun loadFromFile(
        archive: File,
        destDir: File,
        verifyChecksums: Boolean = true,
        log: (String) -> Unit = {},
    ): CodimaBundle {
        return archive.inputStream().use { stream ->
            loadFromStream(
                rawStream = stream,
                archiveName = archive.name,
                destDir = destDir,
                verifyChecksums = verifyChecksums,
                log = log,
            )
        }
    }

    fun loadFromDirectory(
        extractedDir: File,
        archiveName: String,
        verifyChecksums: Boolean = true,
        log: (String) -> Unit = {},
    ): CodimaBundle {
        val root = resolveBundleRoot(extractedDir)
        val manifestFile = File(root, "manifest.json")
        if (!manifestFile.isFile) {
            throw CodimaException(
                "$archiveName is not a CodimaOS bundle (manifest.json not found)"
            )
        }

        if (manifestFile.length() > MAX_MANIFEST_BYTES) {
            throw CodimaException("Bundle manifest is unexpectedly large (> 2 MiB)")
        }
        val manifest = parseManifest(manifestFile.readText())
        validateBundleIdentity(manifest)
        val requiredFiles = validateRequiredBundleFiles(root, manifest)

        if (verifyChecksums) {
            if (manifest.files.isEmpty()) {
                throw CodimaException("Bundle manifest has no SHA-256 file list")
            }
            for (required in requiredFiles) {
                if (!manifest.files.containsKey(required)) {
                    throw CodimaException("Bundle manifest does not provide a SHA-256 checksum for required file: $required")
                }
            }
            for ((name, expectedSha) in manifest.files) {
                val cleanName = sanitizeEntryPath(name)
                if (cleanName.isEmpty() || cleanName != name) {
                    throw CodimaException("Unsafe or non-canonical path in manifest: $name")
                }
                if (!expectedSha.matches(Regex("[0-9a-fA-F]{64}"))) {
                    throw CodimaException("Invalid SHA-256 value in manifest for $name")
                }
                val target = safeChild(root, cleanName)
                if (!target.isFile || target.length() <= 0L) {
                    throw CodimaException("Bundle is missing file listed in manifest: $name")
                }
                val actualSha = sha256Hex(target)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw CodimaException(
                        "Checksum mismatch for $name: $actualSha != $expectedSha"
                    )
                }
            }
            log("verified bundle ${manifest.name} ${manifest.version} (${manifest.files.size} files)")
        } else {
            log("loaded bundle ${manifest.name} ${manifest.version} (checksum verification skipped)")
        }

        return CodimaBundle(root, manifest, archiveName)
    }

    private fun validateBundleIdentity(manifest: BundleManifest) {
        if (manifest.device != "AppleTV2,1" || manifest.board != "k66ap" || manifest.soc != "S5L8930") {
            throw CodimaException(
                "Unsupported bundle target: ${manifest.device} / ${manifest.board} / ${manifest.soc}. " +
                    "This installer only supports AppleTV2,1 (k66ap / S5L8930)."
            )
        }
        if (manifest.name.isBlank() || manifest.version.isBlank()) {
            throw CodimaException("Bundle manifest is missing its name or version")
        }
        if (manifest.initramfs != "embedded" && manifest.initramfs != "separate") {
            throw CodimaException("Unsupported initramfs mode in bundle manifest: ${manifest.initramfs}")
        }
    }

    private fun validateRequiredBundleFiles(root: File, manifest: BundleManifest): List<String> {
        fun exists(name: String): Boolean {
            val clean = sanitizeEntryPath(name)
            if (clean.isEmpty() || clean != name) return false
            val file = safeChild(root, clean)
            return file.isFile && file.length() > 0L
        }

        val required = mutableListOf<String>()
        val hasCombinedKernel = exists("codima-zimage-dtb")
        if (hasCombinedKernel) {
            required += "codima-zimage-dtb"
        } else {
            val kernelName = if (exists(manifest.kernel)) manifest.kernel else "zImage"
            val dtbName = if (exists(manifest.dtb)) manifest.dtb else "s5l8930-apple-k66.dtb"
            if (!exists(kernelName) || !exists(dtbName)) {
                throw CodimaException("Bundle is missing the kernel or Apple TV 2 DTB")
            }
            required += kernelName
            required += dtbName
        }

        val bootloaderName = listOf(
            manifest.bootloader,
            "openiboot_appletv2g_0.3.bin",
            "openiboot.bin",
        ).firstOrNull(::exists) ?: throw CodimaException("Bundle has no usable openiBoot bootloader")
        required += bootloaderName

        if (manifest.initramfs == "separate") {
            if (!exists("rootfs.cpio.gz")) {
                throw CodimaException("Bundle declares a separate initramfs but rootfs.cpio.gz is missing")
            }
            required += "rootfs.cpio.gz"
        }
        return required.distinct()
    }

    private fun resolveBundleRoot(dir: File): File {
        if (File(dir, "manifest.json").isFile) return dir
        val subDirs = dir.listFiles()
            ?.filter { it.isDirectory && it.name != "__MACOSX" }
            ?: emptyList()
        return subDirs.firstOrNull { File(it, "manifest.json").isFile } ?: dir
    }

    private fun registerEntry(budget: ExtractionBudget, path: String) {
        budget.entries++
        if (budget.entries > MAX_ARCHIVE_ENTRIES) {
            throw CodimaException(
                "Bundle contains too many archive entries (limit $MAX_ARCHIVE_ENTRIES)"
            )
        }
        if (!budget.paths.add(path)) {
            throw CodimaException("Duplicate path in bundle archive: $path")
        }
    }

    private fun copyEntryBounded(
        input: InputStream,
        output: OutputStream,
        path: String,
        budget: ExtractionBudget,
    ) {
        val buffer = ByteArray(64 * 1024)
        var fileBytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            val amount = count.toLong()
            if (fileBytes > MAX_SINGLE_FILE_BYTES - amount) {
                throw CodimaException("Bundle entry exceeds the per-file extraction limit: $path")
            }
            if (budget.totalBytes > MAX_TOTAL_EXTRACTED_BYTES - amount) {
                throw CodimaException("Bundle exceeds the total extracted-size limit (512 MiB)")
            }
            output.write(buffer, 0, count)
            fileBytes += amount
            budget.totalBytes += amount
        }
    }

    private class BoundedInputStream(
        input: InputStream,
        private val maxBytes: Long,
    ) : FilterInputStream(input) {
        private var bytesRead = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) {
                if (bytesRead >= maxBytes) {
                    throw CodimaException("Bundle archive exceeds the compressed input limit")
                }
                bytesRead++
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val remaining = maxBytes - bytesRead
            if (remaining <= 0L) {
                val extra = super.read()
                if (extra < 0) return -1
                throw CodimaException("Bundle archive exceeds the compressed input limit")
            }
            val allowed = minOf(length.toLong(), remaining).toInt()
            val count = super.read(buffer, offset, allowed)
            if (count > 0) bytesRead += count.toLong()
            return count
        }
    }

    private fun extractArchive(
        rawStream: InputStream,
        nameHint: String,
        destDir: File,
        log: (String) -> Unit,
        budget: ExtractionBudget = ExtractionBudget(),
    ) {
        val buffered = BufferedInputStream(
            BoundedInputStream(rawStream, MAX_ARCHIVE_INPUT_BYTES),
            64 * 1024,
        )
        buffered.mark(16)
        val magic = ByteArray(6)
        val read = buffered.read(magic)
        buffered.reset()

        val lower = nameHint.lowercase()
        when {
            startsWith(magic, read, ZIP_MAGIC) || lower.endsWith(".zip") -> {
                log("unpacking ZIP container: $nameHint")
                extractZipOrNested(buffered, destDir, log, budget)
            }
            startsWith(magic, read, XZ_MAGIC) || lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> {
                log("unpacking .tar.xz bundle: $nameHint")
                XZInputStream(buffered).use { xz -> extractTar(xz, destDir, budget) }
            }
            startsWith(magic, read, GZ_MAGIC) || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                log("unpacking .tar.gz bundle: $nameHint")
                GzipCompressorInputStream(buffered).use { gz -> extractTar(gz, destDir, budget) }
            }
            startsWith(magic, read, BZ2_MAGIC) || lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") -> {
                log("unpacking .tar.bz2 bundle: $nameHint")
                BZip2CompressorInputStream(buffered).use { bz -> extractTar(bz, destDir, budget) }
            }
            else -> {
                log("unpacking .tar bundle: $nameHint")
                extractTar(buffered, destDir, budget)
            }
        }
    }

    private fun extractZipOrNested(
        input: InputStream,
        destDir: File,
        log: (String) -> Unit,
        budget: ExtractionBudget,
    ) {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val clean = sanitizeEntryPath(entry.name)
                if (clean.isEmpty()) {
                    zip.closeEntry()
                    continue
                }
                val lower = clean.lowercase()
                val nestedArchive = !entry.isDirectory && (
                    lower.endsWith(".tar.xz") ||
                        lower.endsWith(".txz") ||
                        lower.endsWith(".tar.gz") ||
                        lower.endsWith(".tgz") ||
                        lower.endsWith(".tar.bz2") ||
                        lower.endsWith(".tar")
                    )
                registerEntry(budget, clean)
                if (nestedArchive) {
                    log("found nested archive inside ZIP: $clean")
                    extractArchive(NonClosingInputStream(zip), clean, destDir, log, budget)
                    zip.closeEntry()
                    return
                }

                val outFile = safeChild(destDir, clean)
                if (entry.isDirectory) {
                    if (!outFile.exists() && !outFile.mkdirs()) {
                        throw CodimaException("Could not create bundle directory: $clean")
                    }
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out ->
                        copyEntryBounded(zip, out, clean, budget)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private class NonClosingInputStream(input: InputStream) : FilterInputStream(input) {
        override fun close() = Unit
    }

    private fun extractTar(
        input: InputStream,
        destDir: File,
        budget: ExtractionBudget,
    ) {
        TarArchiveInputStream(input).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val clean = sanitizeEntryPath(entry.name)
                if (clean.isEmpty()) continue
                registerEntry(budget, clean)
                if (entry.isDirectory) {
                    val outDir = safeChild(destDir, clean)
                    if (!outDir.exists() && !outDir.mkdirs()) {
                        throw CodimaException("Could not create bundle directory: $clean")
                    }
                } else {
                    if (!entry.isFile) {
                        throw CodimaException("Unsupported special file in bundle archive: $clean")
                    }
                    val outFile = safeChild(destDir, clean)
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out ->
                        copyEntryBounded(tar, out, clean, budget)
                    }
                }
            }
        }
    }

    internal fun sanitizeEntryPath(rawName: String): String {
        if (rawName.startsWith("/")) {
            throw CodimaException("Unsafe absolute path in bundle: $rawName")
        }
        var trimmed = rawName.replace('\\', '/')
        while (trimmed.startsWith("./")) {
            trimmed = trimmed.removePrefix("./")
        }
        trimmed = trimmed.trimEnd('/')
        if (trimmed.isEmpty() || trimmed == ".") return ""
        val parts = trimmed.split('/')
        for (part in parts) {
            if (part == "..") {
                throw CodimaException("Unsafe parent traversal in bundle: $rawName")
            }
        }
        return parts.filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }

    private fun safeChild(baseDir: File, relative: String): File {
        val canonicalBase = baseDir.canonicalFile
        val target = File(canonicalBase, relative).canonicalFile
        val basePath = canonicalBase.path
        if (target.path != basePath && !target.path.startsWith("$basePath${File.separator}")) {
            throw CodimaException("Path escapes bundle directory: $relative")
        }
        return target
    }

    private fun startsWith(buf: ByteArray, len: Int, prefix: ByteArray): Boolean {
        if (len < prefix.size) return false
        for (i in prefix.indices) {
            if (buf[i] != prefix[i]) return false
        }
        return true
    }

    internal fun parseManifest(jsonText: String): BundleManifest {
        val obj = JSONObject(jsonText)
        fun safeManifestPath(key: String, default: String): String {
            val raw = obj.optString(key, default)
            val clean = sanitizeEntryPath(raw)
            if (clean.isEmpty() || clean != raw) {
                throw CodimaException("Unsafe or invalid '$key' path in bundle manifest: $raw")
            }
            return clean
        }
        val filesObj = obj.optJSONObject("files")
        val files = linkedMapOf<String, String>()
        if (filesObj != null) {
            if (filesObj.length() > MAX_ARCHIVE_ENTRIES) {
                throw CodimaException("Bundle manifest contains too many file checksums")
            }
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                files[k] = filesObj.getString(k)
            }
        }
        return BundleManifest(
            name = obj.optString("name", "CodimaOS"),
            version = obj.optString("version", "unknown"),
            device = obj.optString("device", ""),
            board = obj.optString("board", ""),
            soc = obj.optString("soc", ""),
            kernel = safeManifestPath("kernel", "zImage"),
            dtb = safeManifestPath("dtb", "s5l8930-apple-k66.dtb"),
            bootloader = safeManifestPath("bootloader", "openiboot_appletv2g_0.3.bin"),
            bootloaderDisplay = safeManifestPath("bootloader_display", "openiboot_appletv2g_0.3_display.bin"),
            initramfs = obj.optString("initramfs", "embedded"),
            commit = obj.optString("commit", ""),
            builtAt = obj.optString("built_at", ""),
            files = files,
        )
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
