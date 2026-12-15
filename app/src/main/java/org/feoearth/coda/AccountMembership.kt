package org.feoearth.coda

internal enum class AccountValidity(val title: String) { Checking("检查中"), Valid("登录有效"), Expired("登录已失效"), Unknown("状态未知") }

internal data class MusicAccountStatus(val validity: AccountValidity, val membership: String? = null)
