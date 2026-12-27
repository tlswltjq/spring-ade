package com.ade.domain

import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// GitHub App의 webhook에 정해 둔 secret. 설정 ade.app.webhook-secret에서 만든다(AdeConfiguration). 정하지 않았으면 webhook을 받지 않는다.
class WebhookSecret(
    private val value: String?,
) {
    // GitHub가 보낸 것인지. signature는 X-Hub-Signature-256의 값이고, 받은 본문 그대로를 견준다. 예: sha256=757107ea…
    fun verifies(body: ByteArray, signature: String?): Boolean {
        if (value == null) throw WebhookDisabledException()
        val mac: Mac = Mac.getInstance(ALGORITHM).apply { init(SecretKeySpec(value.toByteArray(), ALGORITHM)) }
        val expected: String = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body))
        // 몇 글자나 맞았는지 걸린 시간으로 알 수 없게 끝까지 견준다.
        return MessageDigest.isEqual(expected.toByteArray(), signature.orEmpty().toByteArray())
    }

    override fun toString(): String = "WebhookSecret"

    companion object {
        private const val ALGORITHM = "HmacSHA256"
    }
}

// 받아 둔 webhook. 내용은 두지 않는다.
class Delivery(
    // GitHub가 붙인 id. 다시 보내도 같다.
    val id: String,
    val event: String,
    val action: String?,
    val installationId: Long?,
    // 처리하다가 실패한 횟수.
    val attempts: Int,
    val receivedAt: Instant,
)

// webhook secret을 정하지 않아 받지 않는다.
class WebhookDisabledException : RuntimeException()

// GitHub가 보낸 것이 아니거나, 서버의 secret이 GitHub App의 것과 다르다.
class WebhookSignatureException : RuntimeException()

// 서명은 맞는데 읽을 수 없다.
class InvalidWebhookException : RuntimeException()
