// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal fun PlaybackSourceOption.matchesCurrentPlayback(resource: PlaybackResourceFacts?): Boolean {
    if (resource == null) return false
    if (localKey != null) {
        return facts?.local == resource.local && facts?.cached == resource.cached &&
            facts?.resourceIdentity != null && facts.resourceIdentity == resource.resourceIdentity
    }
    if (resource.local || resource.cached) return false
    val sameSource = when (val choice = selection) {
        is PlaybackSelection.Platform -> resource.platform == choice.provider && resource.scriptId == null
        is PlaybackSelection.Script -> resource.scriptId == choice.id &&
            (choice.provider == null || resource.platform == choice.provider)
    }
    if (!sameSource) return false
    val selectedIdentity = when (val choice = selection) {
        is PlaybackSelection.Platform -> choice.resourceIdentity
        is PlaybackSelection.Script -> choice.resourceIdentity
    }
    if (selectedIdentity != null) return resource.resourceIdentity == selectedIdentity
    val candidateIdentity = facts?.resourceIdentity
    if (resource.resourceIdentity != null && candidateIdentity != null) {
        return resource.resourceIdentity == candidateIdentity
    }
    return when (val choice = selection) {
        is PlaybackSelection.Platform -> choice.quality == null ||
            (resource.requestedQuality ?: resource.verifiedQuality ?: resource.quality?.quality) == choice.quality
        is PlaybackSelection.Script -> if (choice.token != null && resource.requestedToken != null)
            choice.token == resource.requestedToken || choice.token in resource.requestedTokens
        else choice.quality == null ||
            (resource.requestedQuality ?: resource.verifiedQuality ?: resource.quality?.quality) == choice.quality
    }
}

internal fun PlaybackSourceOption.statusLabel(): String = when (state) {
    PlaybackSourceState.Unqueried -> "未查询"
    PlaybackSourceState.Loading -> "查询中"
    PlaybackSourceState.NoMatch -> "不可用"
    PlaybackSourceState.AuthorizationRequired -> "权限不足"
    PlaybackSourceState.RateLimited -> "请求受限"
    PlaybackSourceState.Timeout -> "查询超时"
    PlaybackSourceState.Failed -> "查询失败"
    PlaybackSourceState.Available -> when {
        facts == null || facts.preview || error != null -> "不可用"
        facts.verifiedQuality != null -> "已验证"
        else -> "可播放"
    }
}

internal fun PlaybackSourceOption.qualityTitle(): String {
    val token = (selection as? PlaybackSelection.Script)?.token
    val quality = facts?.verifiedQuality ?: requestedQuality ?: facts?.quality?.quality
    val title = when (quality) {
        AudioQuality.Higher, AudioQuality.Extra -> if (facts?.quality?.bitrate != null) "高品质"
            else PlaybackQualityTarget(quality).label
        null -> token ?: "可用音质"
        else -> quality.label
    }
    return if (token != null && CustomSourceScript.qualityOf(token) == null && quality != null)
        "$title · $token" else title
}
