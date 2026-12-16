// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PluginAuthorityTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"id":"independent","version":"3.1.7","name":"Q","coda":1,"main":"index.js",
         "permissions":["net"],"hosts":["api.example.org"],
         "android":{"services":[{"id":"sign","source":"other","route":"http://api.example.org:8899/sign",
             "target":"https://api.example.org/search","protocol":"http-signature@1"}]},
         "sources":[{"id":"other","name":"Q","requires":["search@1","auth@1"]}]}
    """))
    private val spec = manifest.services.single()
    private val binding = ServiceBinding(spec, "approved", "https://example.org/v2", PluginSecret("fixture"), true, setOf("A"))
    private val record = PluginRecord(manifest, "approved", null, "local", null, true, true,
        mapOf("other" to SourceMode.Enabled), PluginHub.defaults(manifest), mapOf(spec.id to binding),
        selected = mapOf("other" to "A"))

    private fun bridge(snapshot: PluginRecord = record, account: String? = null, current: () -> Boolean = { true }) =
        PluginAccess(snapshot, "other", account, emptyMap(), PluginData(JSONObject()) {}, current = current)

    @Test fun signingConsentIsNeitherPortableNorAnOrdinaryHostGrant() {
        assertEquals("https://example.org/v2", bridge().service(spec, false).endpoint)
        assertFalse("example.org" in bridge().hosts)
        assertThrows(PluginFailure::class.java) { bridge().service(spec, true) }
        assertEquals("signer-account", assertThrows(PluginFailure::class.java) {
            bridge(account = "B").service(spec, true)
        }.code)
        for (changed in listOf(record.copy(digest = "another"), record.copy(approved = false),
            record.copy(enabled = false), record.copy(grants = PluginGrants()))) {
            assertThrows(PluginFailure::class.java) { bridge(changed, "A").service(spec, true) }
        }
        var revision = 3L
        val authorized = bridge(record, "A") { revision == 3L }
        assertEquals("fixture", authorized.service(spec, true).token?.value)
        revision++
        assertEquals("cancelled", assertThrows(PluginFailure::class.java) { authorized.service(spec, true) }.code)
        val other = record.copy(manifest = PluginManifest.parse(manifest.toJson().put("id", "another")))
        val displaced = selectOwners(listOf(record), other).first { it.id == record.id }
        assertEquals(binding.revoke(), displaced.services[spec.id])
    }

    @Test fun restoredSignerRequiresValidStandaloneCredentialsAndExactConsent() {
        val doc = record.encodeRecord()
        val row = doc.getJSONArray("services").getJSONObject(0)
        row.put("token", "Bearer   example-only")
        val restored = decodePluginRecord(doc)
        assertEquals("example-only", bridge(restored).service(spec, false).token?.value)
        assertTrue(restored.services.getValue(spec.id).accounts.isEmpty())
        assertFalse(restored.toString().contains("example-only"))
        for (value in listOf("Bearer Bearer example", "a\nb", 4, "")) {
            row.put("token", value)
            assertTrue(decodePluginRecord(doc).services.isEmpty())
        }
        row.put("token", "example-only").put("anonymous", "true")
        assertFalse(decodePluginRecord(doc).services.getValue(spec.id).anonymous)
    }

    @Test fun tokenChallengeSurvivesUnrelatedAccountRemovalAndCompatibleUpdate() {
        val challenged = binding.challenges
        assertThrows(PluginFailure::class.java) {
            challenged.attempt(null, true, {}) { PluginSignerRoute.checkStatus(401, true) }
        }
        val forgotten = record.forget(spec.source, "A")
        val stage = StagedPlugin(manifest, java.io.File("."), "new", null, record.origin, null)
        val updated = forgotten.servicesFor(stage).getValue(spec.id)
        assertEquals("signer-token-rejected", assertThrows(PluginFailure::class.java) {
            updated.challenges.attempt(null, true, {}) { fail("unexpected exchange") }
        }.code)
        val replacement = forgotten.reviewService(spec, binding.endpoint, "new-token", false, true, emptySet())
        assertTrue(replacement.challenges.state.value.isEmpty())
        assertEquals("new-token", replacement.token?.value)
        assertTrue(forgotten.servicesFor(stage.copy(origin = "elsewhere")).isEmpty())
    }

    @Test fun existingEncryptedPluginStateIgnoresObsoleteAccountPointersAndRetainsScriptProfiles() {
        val profile = PluginLogin("other", "A", "User", null, PluginSecret("""{"token":"session"}"""))
        val old = record.copy(logins = listOf(profile)).encodeRecord()
            .put("accounts", JSONObject().put("other", "unrelated"))
            .put("legacy", org.json.JSONArray().put("other"))
        val restored = decodePluginRecord(old)
        assertEquals("A", restored.active("other"))
        assertEquals(profile.credentials.value, restored.login("other", "A")?.credentials?.value)
        assertFalse(restored.encodeRecord().has("accounts"))
        assertFalse(restored.encodeRecord().has("legacy"))
        assertNull(decodePluginRecord(old.put("selected", JSONObject().put("other", "unrelated"))).active("other"))
    }

    @Test fun adjacentConsumersReuseOneResolutionAndRevocationWinsOverLateResponses() {
        var time = 1L
        val results = PluginAudioResults { time }
        var requests = 0
        fun consume(key: String) = results.get(key) ?: JSONObject().put("seq", ++requests).also { results.put(key, it) }
        val original = consume("song")
        original.put("seq", 100)
        repeat(3) { assertEquals(1, consume("song").getInt("seq")) }
        assertEquals(1, requests)
        assertEquals(2, consume("different").getInt("seq"))
        time += 15_000_000_000L
        assertEquals(3, consume("song").getInt("seq"))
        results.close()
        results.put("song", original)
        assertNull(results.get("song"))
    }

    @Test fun statusRejectionRetiresOnlyTheFailedAnswerAndItsProof() {
        val results = PluginAudioResults()
        val audio = OfficialAudio(java.net.URI("https://example.test/audio"), AudioQuality.Higher,
            verification = AudioVerification.Verified)
        val answer = JSONObject().put("url", audio.url.toString()).put("boundedRanges", true)
        results.put("a", answer)
        results.put("b", answer)
        val late = results.rejection("a", answer)
        results.recordInspection("a", "first", audio)
        late()
        assertTrue(results.refreshRanges("a"))
        assertNull(results.get("a"))
        assertNull(results.inspected("a", "first"))
        assertNotNull(results.get("b"))
        results.put("a", answer)
        late()
        assertFalse(results.refreshRanges("a"))
        assertNotNull(results.get("a"))
    }

    @Test fun mediaEvidenceCannotOutliveItsAnswerOrBeAppliedToAnotherAddress() {
        var time = 1L
        val results = PluginAudioResults { time }
        val audio = OfficialAudio(java.net.URI("https://example.test/audio"), AudioQuality.Lossless,
            verification = AudioVerification.Verified)
        results.put("song", JSONObject().put("url", audio.url.toString()))
        results.recordInspection("song", "address-1", audio)
        assertEquals(audio, results.inspected("song", "address-1"))
        assertNull(results.inspected("song", "address-2"))
        results.put("song", JSONObject().put("url", "https://example.test/new"))
        assertNull(results.inspected("song", "address-1"))
        results.recordInspection("song", "address-2", audio)
        time += 15_000_000_000L
        assertNull(results.inspected("song", "address-2"))
        results.put("song", JSONObject().put("url", "https://example.test/audio?exp=10000000"))
        assertNull(results.get("song"))
    }

    @Test fun fileReadChecksByteRangeAndCancellationBeforeDeliveringData() {
        val bytes = "a\u0000🍏中文".toByteArray()
        val file = PluginFile("track", bytes.size.toLong(), "audio/mpeg") { bytes.inputStream() }
        assertArrayEquals(bytes.copyOfRange(1, 6), Base64.getDecoder().decode(file.readSlice(1, 5) {}))
        assertThrows(PluginFailure::class.java) { file.readSlice(2, Long.MAX_VALUE) {} }
        assertThrows(PluginFailure::class.java) { file.readSlice(-1, 0) {} }
        assertThrows(InterruptedException::class.java) { file.readSlice(0, -1) { throw InterruptedException() } }
    }
}
