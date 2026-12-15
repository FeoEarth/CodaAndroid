// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class PluginExperienceTest {
    private fun staged(id: String, source: String = id): StagedPlugin {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"$id","name":"$id","version":"2.0.0","main":"entry.js","coda":1,
            "permissions":["net","files.pick","ui.web"],"hosts":["example.org"],
            "sources":[{"id":"$source","name":"Music","requires":["auth@1","search@1"]}]}
        """))
        return StagedPlugin(manifest, File(id), "new", null, "local", null)
    }

    private fun installed(name: String, source: String) = PluginRecord(
        staged(name, source).manifest, "before", null, "local", null, true, true,
        mapOf(source to SourceMode.Enabled), PluginGrants(),
    )

    @Test fun bulkPermissionsRetainExistingGrantsOnlyForTheSamePublisher() = runBlocking {
        val old = installed("one", "one").copy(grants = PluginGrants(
            setOf("net", "ui.web"), setOf("example.org"), migratePluginAddresses(setOf("example.org"), setOf("example.org"), emptySet()), loginPage = true))
        val batch = PluginBatch(listOf("one", "two", "three").map { PreparedPlugin(staged(it), listOf(old)) })
        assertEquals(old.grants, batch.selected.first().grants)
        assertTrue(batch.selected.drop(1).all { it.grants.addresses.isEmpty() && !it.grants.loginPage &&
            "ui.web" in it.grants.permissions && "files.pick" in it.grants.permissions })
        batch.decisions.last().included = false
        batch.permit("files.pick", true)
        batch.decisions[1].apply { grants = grants.withPermission("files.pick", false) }
        assertEquals(listOf(true, false, true), batch.decisions.map { "files.pick" in it.grants.permissions })
        batch.choose(InstallMode.Disabled)
        batch.confirm()
        val approved = requireNotNull(batch.result.await())
        assertEquals(2, approved.size)
        assertTrue(approved.none { it.enable })
        assertEquals(old.grants, approved.first().grants)
        assertEquals(PluginGrants(), approved.last().grants)
    }

    @Test fun oneApprovalCoversOnlyDeclaredPublicAccessAndUserInitiatedFeatures() = runBlocking {
        val raw = staged("music").manifest.toJson()
        raw.getJSONArray("hosts").put("*.example.net").put("*").put("speaker.lan").put("192.168.1.3")
        raw.getJSONArray("permissions").put("storage").put("secrets")
        raw.getJSONArray("sources").getJSONObject(0).getJSONArray("requires").put("playback.audio@1").put("reports@1")
        raw.put("network", JSONObject("""{"http":["example.org:8080","192.168.1.3","speaker.lan"],
            "local":["http://speaker.example.org"],"mediaHttp":["cdn.example.org"]}"""))
        val inspected = PluginManifest.parse(raw).inspectEntry("""coda.ui.openPage("http://hint.example.org")""")
        assertFalse(PluginHub.defaults(inspected).loginPage)
        val manifest = PluginManifest.parse(raw.put("android", JSONObject().put("interactiveLogin", true)))
            .inspectEntry("""fetch("http://hint.example.org")""")
        val fresh = PreparedPlugin(staged("music").copy(manifest = manifest), emptyList())
        val batch = PluginBatch(listOf(fresh, PreparedPlugin(staged("second"), emptyList())))
        batch.confirm()
        val approvals = requireNotNull(batch.result.await())
        assertTrue(approvals.all { it.enable })
        val grants = approvals.first().grants
        grants.validate(manifest)
        assertEquals(manifest.permissions, grants.permissions)
        assertFalse(grants.loginPage) // a programmable page is separate from ordinary sign-in
        assertTrue(grants.dynamicMedia)
        assertEquals(setOf("example.org", "*.example.net"), grants.hosts)
        assertEquals(setOf("http://example.org:8080", "http://cdn.example.org"), grants.addresses.keys)
        assertEquals(true, grants.addresses.getValue("http://example.org:8080").cleartext)
        assertEquals(true, grants.addresses.getValue("http://cdn.example.org").audio)
        assertTrue(grants.addresses.values.none { it.credentials || it.localIp != null })
        assertTrue("reports" in grants.deniedFeatures && "upload" in grants.deniedFeatures)
        assertFalse(grants.withPermission("net", false).dynamicMedia)
        assertFalse(grants.withFeature("playback", false).dynamicMedia)
    }

    @Test fun updatesIgnoreHintsAndRetainRefusalsWithoutOptingIntoNewScope() {
        val refusal = AddressGrant.deny("http://denied.example.org")
        val old = installed("one", "one").copy(grants = PluginGrants(
            permissions = setOf("net"), addresses = mapOf(refusal.origin to refusal)))
        val hints = old.manifest.inspectEntry("""fetch("http://extra.example.org"); coda.ui.openPage()""")
        assertTrue(hints.newAccessSince(old.manifest).isEmpty())
        val raw = old.manifest.toJson()
        raw.getJSONArray("permissions").put("storage")
        raw.getJSONArray("hosts").put("new.example.org")
        raw.getJSONArray("sources").getJSONObject(0).getJSONArray("requires").put("playback.audio@1")
        raw.put("network", JSONObject("""{"http":["new.example.org","denied.example.org"]}"""))
        val item = PreparedPlugin(staged("one").copy(manifest = PluginManifest.parse(raw)), listOf(old))
        assertTrue(item.additions.isNotEmpty())
        val grants = item.defaults
        grants.validate(item.manifest)
        assertEquals(old.grants.permissions, grants.permissions)
        assertTrue(grants.hosts.isEmpty())
        assertEquals(old.grants.addresses, grants.addresses)
        assertFalse(grants.loginPage || grants.dynamicMedia)
        assertTrue("playback" in grants.deniedFeatures)
    }

    @Test fun addressDecisionDuringReviewCannotBeOverwrittenByTheStagedUpdate() {
        val old = installed("one", "one").copy(grants = PluginGrants(permissions = setOf("net")))
        val update = PreparedPlugin(staged("one"), listOf(old))
        val denial = AddressGrant.deny("https://music.example.org")
        val live = old.copy(grants = old.grants.copy(addresses = mapOf(denial.origin to denial)))
        update.recheck(listOf(old), true)
        assertThrows(IllegalStateException::class.java) { update.recheck(listOf(live), true) }
        assertThrows(IllegalStateException::class.java) { update.recheck(listOf(live), false) }
    }

    @Test fun ownerChangeDuringReviewRequiresReviewAgainEvenWhenIdIsReused() {
        val old = installed("old", "source")
        val item = PreparedPlugin(staged("replacement", "source"), listOf(old))
        val batch = PluginBatch(listOf(item))
        assertNotNull(batch.issue)
        batch.decisions.single().confirmedOwner = true
        assertNull(batch.issue)
        item.recheck(listOf(old), true)
        assertThrows(IllegalStateException::class.java) { item.recheck(listOf(old.copy(installation = "other")), true) }
        val changed = installed("replacement", "source").copy(signedBy = "pinned")
        assertThrows(IllegalArgumentException::class.java) { PreparedPlugin(item.staged, listOf(changed)) }
    }

    @Test fun aFailedCommitDoesNotStopTheQueueAndStopCannotInterruptTheCurrentCommit() = runBlocking {
        val committed = mutableListOf<String>()
        val reports = mutableListOf<String>()
        lateinit var queue: PluginInstallQueue
        queue = PluginInstallQueue({}, { reports.add(it) }, commit = { approval ->
            if (approval.item.manifest.id == "one") throw IOException("fixture failure")
            check(queue.committing)
            queue.stop()
            committed += approval.item.manifest.id
        }) { review ->
            review.choose(InstallMode.Individual)
            assertNotNull(review.issue)
            repeat(3) { review.next() }
            review.confirm()
            review.result.await()
        }
        queue.attempt("读取损坏的包") { throw IOException("fixture") }
        for (id in listOf("one", "two", "three")) queue.stage { staged(id) }
        queue.submit()
        assertEquals(listOf("two"), committed)
        assertTrue(reports.last().contains("成功 1 项，失败 2 项，未执行 1 项"))
    }

    @Test fun incompleteProfileIsNotAnInvalidLoginAndAnIdIsNotACompleteProfile() = runBlocking {
        val state = JSONObject().put("credentials", JSONObject().put("userid", "42")).put("nickname", "Music")
        val partial = confirmedPluginLogin(state, "v", "Music") { throw PluginFailure("network", "offline") }
        assertEquals("42", partial.profile.getString("userId"))
        assertFalse(partial.profile.has("nickname"))
        val mismatch = runCatching {
            confirmedPluginLogin(state, "v", "Music") { JSONObject().put("userId", "0") }
        }.exceptionOrNull()
        assertEquals(LoginReason.Profile, (mismatch as LoginIssue).reason)
        val expired = runCatching {
            confirmedPluginLogin(state, "v", "Music") { throw PluginFailure("auth-required", "expired") }
        }.exceptionOrNull()
        assertEquals("auth-required", (expired as PluginFailure).code)
        state.put("nickname", "Alice").put("avatarUrl", "https://example.org/a.png")
        val complete = confirmedPluginLogin(state, "v", "Music") { error("Repeated lookup") }
        assertEquals("Alice", complete.profile.getString("nickname"))
    }

    @Test fun credentialsRequireConfirmationAndFreeTextIsNeverALogField() = runBlocking {
        val response = JSONObject().put("credentials", JSONObject().put("session", "fake"))
        var count = 0
        val login = confirmedPluginLogin(response, "v", "Music") {
            count++
            JSONObject().put("userId", "001245678901234567891").put("nickname", "Music")
        }
        assertEquals(1, count)
        assertEquals("001245678901234567891", login.profile.getString("userId"))
        val missing = runCatching { confirmedPluginLogin(JSONObject(), "v", "Music") { error("unexpected") } }.exceptionOrNull()
        assertEquals(LoginReason.MissingCredentials, (missing as LoginIssue).reason)
        val marker = "123456"
        val unsafe = PluginFailure("token=$marker", "private $marker", JSONObject().put("code", marker))
        val fields = PluginLogFields.create(staged("demo").manifest, PluginStage.Submit, PluginOutcome.Failed,
            "Authorization: $marker", unsafe, loginIssue(unsafe))
        assertFalse(fields.json().toString().contains(marker))
        assertNull(fields.member)
        assertEquals("other", fields.code)
    }

    @Test fun externalVerificationAndSmsFeedbackAreScopedAndRedacted() {
        val old = installed("one", "one").copy(grants = PluginGrants(setOf("net"), setOf("example.org")))
        assertNull(loginRestriction(old, PluginLoginMethod.QR))
        assertNull(loginRestriction(old, PluginLoginMethod.SMS))
        assertNotNull(loginRestriction(old, PluginLoginMethod.Web))
        assertEquals("012345", otpInput("验证码 ０１２３４５，5 分钟有效"))
        assertEquals("", otpInput("验证码 123456 订单 654321"))
        val denied = loginIssue(PluginFailure("rejected", "验证码已过期 012345"))
        assertTrue(denied.expired)
        assertFalse(denied.message.orEmpty().contains("012345"))
        val limited = loginIssue(PluginFailure("rate-limited", "hidden", JSONObject().put("retryAfter", 125)))
        assertEquals(125, limited.retrySeconds)
        assertEquals(SettingsPage.PluginService, loginIssue(PluginFailure("signer-permission", "")).help)
    }
}
