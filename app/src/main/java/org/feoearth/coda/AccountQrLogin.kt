package org.feoearth.coda

internal class LoginQrExpired : java.io.IOException("二维码已过期，请刷新")

internal data class AccountQrProgress(
    val phase: QrLoginPhase, val message: String, val url: String? = null, val image: ByteArray? = null,
)
