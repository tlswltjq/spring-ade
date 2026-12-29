package com.ade.domain

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.storage.FakeGitHubApp
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.io.path.createDirectory
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GitHubAppIdentityTest(
    @param:TempDir private val temp: Path,
) {
    @Test
    @DisplayName("GitHub가 주는 PKCS#1과, 바꿔 둔 PKCS#8의 private key를 모두 읽는다")
    fun readsBoth() {
        listOf(1024, 2048, 4096).forEach { size ->
            val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(size) }.generateKeyPair()
            val pkcs8: ByteArray = keys.private.encoded
            // PKCS#8의 마지막 값이 PKCS#1이다. 그 앞은 key의 길이에 상관없이 26 byte다.
            val pkcs1: ByteArray = pkcs8.copyOfRange(26, pkcs8.size)

            assertArrayEquals(pkcs8, readPrivateKey(write("PRIVATE KEY", pkcs8)).encoded)
            assertArrayEquals(pkcs8, readPrivateKey(write("RSA PRIVATE KEY", pkcs1)).encoded)
        }
    }

    @Test
    @DisplayName("읽을 수 없는 key는 어느 파일인지만 알리고 내용은 알리지 않는다")
    fun rejects() {
        val real: Path = FakeGitHubApp(temp.resolve("repositories").createDirectory()).use { it.writePrivateKey(temp.resolve("real.pem")) }
        val lines: List<String> = real.readLines()
        val broken: Path = temp.resolve("broken.pem").apply { writeText((lines.take(5) + lines.takeLast(1)).joinToString("\n")) }
        val other: Path = temp.resolve("other.pem").apply { writeText("ghp_secret-token") }
        val certificate: Path = temp.resolve("public.pem").apply { writeText(lines.joinToString("\n").replace("RSA PRIVATE KEY", "PUBLIC KEY")) }

        listOf(broken, other, certificate, temp.resolve("none.pem"), temp).forEach { file ->
            val message: String = assertThrows(IllegalArgumentException::class.java) { readPrivateKey(file) }.message.orEmpty()
            assertTrue("$file" in message && "ade.app.private-key-path" in message, message)
            assertFalse("secret-token" in message || lines[2] in message, message)
        }
    }

    @Test
    @DisplayName("App의 id나 key를 적지 않았으면 무엇을 적어야 하는지 알린다. key는 글로 바꿔도 나오지 않는다")
    fun requiresSettings() {
        fun problem(app: AdeProperties.App): String = assertThrows(IllegalArgumentException::class.java) { AdeConfiguration().gitHubAppIdentity(AdeProperties(app = app)) }.message.orEmpty()

        assertTrue("ade.app.id" in problem(AdeProperties.App()))
        assertTrue("ade.app.private-key-path" in problem(AdeProperties.App(id = 1)))
        assertEquals("GitHubAppIdentity(1)", GitHubAppIdentity(1, "ade", KeyPairGenerator.getInstance("RSA").generateKeyPair().private).toString())
    }

    private fun write(type: String, content: ByteArray): Path =
        temp.resolve("key.pem").apply { writeText("-----BEGIN $type-----\n${Base64.getMimeEncoder().encodeToString(content)}\n-----END $type-----\n") }
}
