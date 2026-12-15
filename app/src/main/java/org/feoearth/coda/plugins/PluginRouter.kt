// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** Only Android call sites may choose a platform. Capability strings are
 * resolved against the registration of its current owner for this generation. */
internal class PluginRouter(private val lifecycle: PluginLifecycle, private val context: Application) {
    private val guestRequests = GuestRequestGate()

    private fun owner(provider: MusicProvider) =
        lifecycle.owner(provider.sourceId) ?: throw PluginFailure("unsupported", "来源不可用，请在「设置 → 插件」中检查")
    fun supports(p: MusicProvider, feature: PlatformCapability): Boolean {
        fun has(cap: String, vararg methods: String) = methods.any { supports(p, "$cap@1", it) }
        return when (feature) {
            PlatformCapability.Login -> pluginLoginMethods { has("auth", it) }.isNotEmpty()
            PlatformCapability.UserPlaylists -> has("library", "getUserPlaylists")
            PlatformCapability.PlaylistCreation -> has("mutations", "createPlaylist")
            PlatformCapability.Collections -> has("library", "getUserAlbums", "getFollowedArtists")
            PlatformCapability.PlayRanking -> has("coda.stats", "getPlayRanking", "getListeningRank")
            PlatformCapability.Search -> has("search", "searchSongs", "searchAlbums", "searchPlaylists", "searchArtists")
            PlatformCapability.Suggestions -> has("search", "suggestions")
            PlatformCapability.Charts -> has("coda.charts", "getToplists")
            PlatformCapability.Playback -> has("playback.audio", "getAudioSource")
            PlatformCapability.Lyrics -> has("lyrics", "getLyrics")
            PlatformCapability.Comments -> has("coda.comments", "getComments")
            PlatformCapability.Cloud -> has("coda.cloud", "getCloudTracks")
            PlatformCapability.RecentPlays -> has("library", "getRecentSongs")
        }
    }

    fun supports(provider: MusicProvider, capability: String, member: String): Boolean {
        val r = lifecycle.owner(provider.sourceId) ?: return false
        val registration = lifecycle.metadata(r, provider.sourceId) ?: return false
        return (!registration.optBoolean("_unavailable") || capability == "auth@1") &&
            PluginFeatures.control(capability, member) !in r.grants.deniedFeatures &&
            registration.optJSONObject(capability)?.opt(member) == true
    }

    fun session(provider: MusicProvider, login: Boolean = false, r: PluginRecord = owner(provider)): PluginSessions.Session =
        lifecycle.sessions.get(r, provider.sourceId, login) { lifecycle.current(r) }

    fun call(provider: MusicProvider, capability: String, member: String, args: JSONArray, expectedRevision: String?): Any? {
        if (capability == "auth@1" && (member == "cancelLogin" || member == "cancelQr")) {
            // Cleanup is optional and owns no authority to create or recover a login.
            val record = lifecycle.owner(provider.sourceId) ?: return null
            val session = if ((expectedRevision == null || expectedRevision == PluginHub.revision(provider)) &&
                supports(provider, capability, member)) lifecycle.sessions.claimLoginCleanup(record, provider.sourceId) else null
            if (session == null) {
                pluginResult(record.manifest, PluginStage.Route, "$capability.$member", outcome = PluginOutcome.Skipped)
                return null
            }
            return session.invoke(capability, member, args)
        }
        val record = owner(provider)
        if (expectedRevision != null && expectedRevision != PluginHub.revision(provider))
            throw PluginFailure("cancelled", "账号或插件授权已变更")
        return CodaLogger.withTrace(CodaLogger.current() ?: CodaLogger.child()) {
            guestRequests.invoke(record, provider.sourceId, capability, member, args, route = {
                pluginSpan(record.manifest, PluginStage.Route, "$capability.$member",
                    final = capability != "playback.audio@1" && capability != "lyrics@1") {
                    resolve(record, provider, capability, member, args)
                }
            }) { instance -> instance.invoke(capability, member, args) }
        }
    }

    private fun resolve(
        record: PluginRecord, provider: MusicProvider, capability: String, member: String,
        args: JSONArray,
    ): PluginSessions.Session {
        if (PluginFeatures.control(capability, member) in record.grants.deniedFeatures)
            denyPlugin("请在插件权限中开启该功能")
        if (!supports(provider, capability, member)) throw PluginFailure("unsupported", "插件未提供此功能")
        if (capability == "auth@1" && member in setOf("checkLogin", "smsLogin", "getProfile"))
            return lifecycle.sessions.pendingLogin(record, provider.sourceId)
        val login = capability == "auth@1" && member in setOf("createQr", "sendSmsCode", "webLogin")
        val instance = session(provider, login, record)
        // The lifecycle alone can push credentials. A delayed status check cannot
        // supply credentials captured before a change of account or script.
        if (capability == "auth@1") {
            if (member in setOf("restoreSession", "refreshSession", "revoke")) denyPlugin("需要账号授权")
            if (member in setOf("validate", "getMembership")) {
                if (instance.account == null) throw PluginFailure("auth-required", "请先登录")
                args.put(0, JSONObject(instance.validationCredentials()))
            }
        }
        return instance
    }

    fun upload(provider: MusicProvider, uri: Uri, expectedRevision: String?) {
        val record = owner(provider)
        if (expectedRevision != null && expectedRevision != PluginHub.revision(provider))
            throw PluginFailure("cancelled", "账号或插件授权已变更")
        if (!supports(provider, "coda.cloud@1", "uploadCloudFile")) denyPlugin("请在插件权限中允许上传")
        val instance = session(provider, false, record)
        instance.access.requirePermission("files.pick")
        val handles = instance.access.handles
        val handle = handles.register(context, uri)
        try {
            instance.invoke("coda.cloud@1", "uploadCloudFile", JSONArray().put(handle))
        } finally {
            handles.release(handle)
        }
    }
}
