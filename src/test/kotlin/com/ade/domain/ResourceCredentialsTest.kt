package com.ade.domain

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ResourceCredentialsTest {
    private val token = "sk-ant-oat01-" + "aB3_dE6-gH9".repeat(8) + "AA"
    private val credentials = ResourceCredentials(mapOf("main" to token, "short" to "short-key"))

    @Test
    @DisplayName("그대로 적은 것과, base64나 16진수로 바꿔 적은 것을 가린다")
    fun masksEncodedCredentials() {
        assertEquals("앞 *** 뒤 ***", credentials.mask("앞 $token 뒤 short-key"))
        // 앞에 붙은 글의 길이에 따라 base64의 모양이 달라진다.
        listOf("", "a", "ab", "x-access-token:", "{\"token\":\"").forEach { prefix ->
            listOf(Base64.getEncoder(), Base64.getUrlEncoder(), Base64.getMimeEncoder()).forEach { encoder ->
                val encoded: String = encoder.encodeToString("$prefix$token\"}".toByteArray())
                assertTrue(credentials.isIn(encoded), encoded)
                // 남은 것을 풀어도 token의 비밀인 부분이 거의 나오지 않는다.
                val left: String = credentials.mask(encoded).replace("***", " ")
                assertTrue(left.split(" ", "\r\n").all { it.length < 48 }, left)
            }
        }
        assertEquals("***", credentials.mask(hex(token)))
        // xxd -p는 60자마다 줄을 바꾼다. 앞에 붙은 글의 길이에 따라 끊기는 곳이 달라진다.
        (0..30).forEach { before ->
            val left: String = credentials.mask(hex("x".repeat(before) + token).chunked(60).joinToString("\n"))
            assertTrue(left.lines().drop(1).dropLast(1).all { "***" in it }, left)
        }
        // 종류를 알리는 앞부분은 비밀이 아니다. 예시로 적은 것까지 가리지 않는다.
        assertEquals(hex("sk-ant-oat01-"), credentials.mask(hex("sk-ant-oat01-")))
    }

    @Test
    @DisplayName("잘려서 일부만 남은 것도 가린다. 종류를 알리는 앞부분만 있는 예시는 그대로 둔다")
    fun masksPieces() {
        assertFalse(credentials.mask(token.drop(5)).contains(token.takeLast(40)))
        assertFalse(credentials.mask(token.dropLast(5)).contains(token.substring(13, 40)))
        listOf("sk-ant-oat01-...", "sk-ant-oat01-여기에_적는다", "aB3_dE6-gH9").forEach { assertEquals(it, credentials.mask(it)) }
    }

    private fun hex(text: String): String = text.toByteArray().joinToString("") { "%02x".format(it) }
}
