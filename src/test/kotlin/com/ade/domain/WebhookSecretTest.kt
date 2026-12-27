package com.ade.domain

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class WebhookSecretTest {
    // GitHub의 문서에 있는 값이다. https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries
    private val body: ByteArray = "Hello, World!".toByteArray()
    private val signature = "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17"

    @Test
    @DisplayName("GitHub가 문서에 적은 서명과 같게 계산한다")
    fun matchesDocument() {
        assertTrue(WebhookSecret("It's a Secret to Everybody").verifies(body, signature))
        assertFalse(WebhookSecret("It's a secret to Everybody").verifies(body, signature))
    }

    @Test
    @DisplayName("secret을 정하지 않았으면 서명과 상관없이 받지 않는다")
    fun disabledWithoutSecret() {
        assertThrows(WebhookDisabledException::class.java) { WebhookSecret(null).verifies(body, signature) }
    }
}
