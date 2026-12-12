package io.codima.installer.update

import android.content.Context
import io.codima.installer.usb.CodimaException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class CodimaUpdate(
    val tag: String,
    val versionLabel: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
)

object UpdateRepository {
    private const val REPO = "certier/CodimaOS"
    private const val API = "https://api.github.com/repos/$REPO"
    private const val USER_AGENT = "CodimaOS-Android-Installer"
    private const val ASSET_PREFIX = "CodimaOS-atv2-"
    private const val MAX_BUNDLE_BYTES = 512L * 1024L * 1024L

    suspend fun fetchLatest(log: (String) -> Unit): CodimaUpdate = withContext(Dispatchers.IO) {
        log("checking github.com/$REPO for the latest release...")

        val releases = mutableListOf<JSONObject>()
        runCatching { JSONObject(getText("$API/releases/latest")) }
            .onSuccess { releases.add(it) }
            .onFailure { log("latest release lookup failed: ${it.message}") }

        val latestHasBundle = releases.firstOrNull()?.let { selectBundleAsset(it) != null } == true
        if (!latestHasBundle) {
            val array = runCatching { JSONArray(getText("$API/releases?per_page=20")) }
                .getOrElse { throw CodimaException("Could not query GitHub releases: ${it.message}") }
            for (i in 0 until array.length()) {
                val release = array.optJSONObject(i) ?: continue
                val tag = release.optString("tag_name")
                if (releases.none { it.optString("tag_name") == tag }) {
                    releases.add(release)
                }
            }
        }

        for (release in releases) {
            if (release.optBoolean("draft")) continue
            val asset = selectBundleAsset(release) ?: continue
            val sha = resolveSha256(release, asset, log)
            if (sha.isNullOrBlank()) {
                log("release ${release.optString("tag_name")} has no SHA-256 digest; skipping")
                continue
            }
            log(
                "latest CodimaOS: ${release.optString("tag_name")} " +
                    "(${asset.optString("name")}, ${humanBytes(asset.optLong("size", 0L))})"
            )
            return@withContext CodimaUpdate(
                tag = release.optString("tag_name", "unknown"),
                versionLabel = release.optString("name").ifBlank {
                    release.optString("tag_name", "CodimaOS")
                },
                assetName = asset.getString("name"),
                downloadUrl = asset.getString("browser_download_url"),
                sha256 = sha,
                sizeBytes = asset.optLong("size", 0L),
            )
        }
        throw CodimaException("No CodimaOS release with a downloadable bundle was found.")
    }

    suspend fun download(
        context: Context,
        update: CodimaUpdate,
        log: (String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val destination = File(dir, update.assetName)
        val partial = File(dir, "${update.assetName}.part")

        log("downloading ${update.assetName} (${humanBytes(update.sizeBytes)})")
        val connection = openConnection(update.downloadUrl)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw CodimaException("Download failed with HTTP $code")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_BUNDLE_BYTES) {
                            throw CodimaException("Bundle is unexpectedly large (> 512 MiB)")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(update.sha256.trim(), ignoreCase = true)) {
                partial.delete()
                throw CodimaException(
                    "SHA-256 mismatch for ${update.assetName}: got $actual, expected ${update.sha256}"
                )
            }
            if (destination.exists()) destination.delete()
            if (!partial.renameTo(destination)) {
                throw CodimaException("Could not move bundle into ${destination.absolutePath}")
            }
            log("verified ${update.assetName} (${humanBytes(total)}, sha256 ${actual.take(16)}...)")
            destination
        } finally {
            connection.disconnect()
        }
    }

    internal fun selectBundleAsset(release: JSONObject): JSONObject? {
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (name.startsWith(ASSET_PREFIX) && name.endsWith(".tar.gz")) {
                return asset
            }
        }
        return null
    }

    internal fun parseSha256(text: String): String? {
        val match = Regex("(?i)\\b([0-9a-f]{64})\\b").find(text.trim()) ?: return null
        return match.groupValues[1].lowercase()
    }

    private fun resolveSha256(
        release: JSONObject,
        bundleAsset: JSONObject,
        log: (String) -> Unit,
    ): String? {
        val bundleName = bundleAsset.optString("name")
        val assets = release.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") == "$bundleName.sha256") {
                    runCatching {
                        getText(asset.getString("browser_download_url"))
                    }.onSuccess { text ->
                        parseSha256(text)?.let { return it }
                        log("$bundleName.sha256 did not contain a SHA-256 digest")
                    }.onFailure {
                        log("could not read $bundleName.sha256: ${it.message}")
                    }
                }
            }
        }
        return assetDigest(bundleAsset)
    }

    internal fun assetDigest(asset: JSONObject): String? {
        val digest = asset.optString("digest")
        if (!digest.startsWith("sha256:")) return null
        return parseSha256(digest.removePrefix("sha256:"))
    }

    private fun getText(url: String): String {
        val connection = openConnection(url)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                val body = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw CodimaException(
                    "GitHub request failed with HTTP $code" +
                        if (body.isNotBlank()) ": ${body.take(200)}" else ""
                )
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return connection
    }

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "%.1f MiB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.1f KiB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
