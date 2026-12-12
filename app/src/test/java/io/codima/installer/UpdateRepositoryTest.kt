package io.codima.installer.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateRepositoryTest {

    private fun asset(name: String, digest: String? = null): JSONObject {
        val json = JSONObject()
            .put("name", name)
            .put("size", 1234)
            .put("browser_download_url", "https://example.invalid/$name")
        if (digest != null) json.put("digest", digest)
        return json
    }

    private fun release(assets: List<JSONObject>): JSONObject {
        return JSONObject()
            .put("tag_name", "latest")
            .put("name", "CodimaOS latest")
            .put("draft", false)
            .put("assets", JSONArray(assets))
    }

    @Test
    fun picksBundleAssetAndIgnoresChecksumAsset() {
        val selected = UpdateRepository.selectBundleAsset(
            release(
                listOf(
                    asset("CodimaOS-atv2-0.1.0.tar.gz.sha256"),
                    asset("CodimaOS-Installer.apk"),
                    asset("CodimaOS-atv2-0.1.0.tar.gz"),
                )
            )
        )
        assertNotNull(selected)
        assertEquals("CodimaOS-atv2-0.1.0.tar.gz", selected!!.getString("name"))
    }

    @Test
    fun returnsNullWhenReleaseHasNoBundle() {
        assertNull(
            UpdateRepository.selectBundleAsset(
                release(listOf(asset("CodimaOS-atv2-0.1.0.tar.gz.sha256")))
            )
        )
    }

    @Test
    fun parsesSha256sumOutput() {
        val checksum = "7282c68e34d6dda2329fff33624445286821df990a8f105d741202ca3b4a0aa7  CodimaOS-atv2-0.1.0.tar.gz"
        assertEquals(
            "7282c68e34d6dda2329fff33624445286821df990a8f105d741202ca3b4a0aa7",
            UpdateRepository.parseSha256(checksum),
        )
    }

    @Test
    fun parsesGitHubAssetDigest() {
        assertEquals(
            "3e6ddad1ab7b994eca74348c5e1194ab8b25806c22272b32fa16912ee1df1745",
            UpdateRepository.assetDigest(
                asset(
                    "CodimaOS-atv2-0.1.0.tar.gz",
                    "sha256:3e6ddad1ab7b994eca74348c5e1194ab8b25806c22272b32fa16912ee1df1745",
                )
            ),
        )
        assertNull(UpdateRepository.assetDigest(asset("CodimaOS-atv2-0.1.0.tar.gz")))
    }
}
