package com.ade.domain

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

// 이 서버가 쓰는 GitHub App. 설정 ade.app에서 만든다(AdeConfiguration).
class GitHubAppIdentity(
    val id: Long,
    // App으로서 부르는 요청에 서명한다. memory에만 둔다.
    val privateKey: PrivateKey,
    // App의 주소(github.com/apps/<slug>)에 나오는 이름. App이 한 일은 "<slug>[bot]"이 한 것으로 나온다.
    val slug: String? = null,
) {
    override fun toString(): String = "GitHubAppIdentity($id)"
}

// GitHub에서 받은 private key 파일(PEM)을 읽는다. 읽을 수 없으면 IllegalArgumentException이다. 설명에 파일의 내용을 넣지 않는다.
fun readPrivateKey(path: Path): PrivateKey {
    val text: String = try {
        Files.readString(path, Charsets.ISO_8859_1)
    } catch (e: IOException) {
        throw IllegalArgumentException("${KEY_SETTING}의 파일을 읽을 수 없습니다: $path (${e.javaClass.simpleName})")
    }
    val (type: String, content: String) = PEM.find(text)?.destructured ?: throw IllegalArgumentException("${KEY_SETTING}의 파일에 private key(PEM)가 없습니다: $path")
    // 원인의 설명에 key의 조각이 섞일 수 있어 이어 붙이지 않는다.
    return try {
        val der: ByteArray = Base64.getMimeDecoder().decode(content)
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(if (type == PKCS1) wrap(der) else der))
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("${KEY_SETTING}의 파일이 깨졌습니다: $path")
    } catch (e: GeneralSecurityException) {
        throw IllegalArgumentException("${KEY_SETTING}의 파일이 RSA private key가 아닙니다: $path")
    }
}

// 이 컴퓨터의 다른 사용자도 읽을 수 있는 파일인지.
fun isReadableByOthers(file: Path): Boolean {
    if ("posix" !in file.fileSystem.supportedFileAttributeViews()) return false
    return Files.getPosixFilePermissions(file).any { it == PosixFilePermission.GROUP_READ || it == PosixFilePermission.OTHERS_READ }
}

// GitHub는 PKCS#1로 주는데 JDK는 PKCS#8만 읽는다. PKCS#8은 PKCS#1에 "RSA key다"라는 머리를 붙인 것이다.
private fun wrap(pkcs1: ByteArray): ByteArray = der(0x30, RSA_HEADER + der(0x04, pkcs1))

// DER의 값 하나. 종류, 길이, 내용이다.
private fun der(tag: Int, content: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(tag)
    if (content.size < 128) {
        out.write(content.size)
    } else {
        // 긴 것은 길이가 몇 byte인지부터 적는다.
        val length: List<Int> = generateSequence(content.size) { it shr 8 }.takeWhile { it > 0 }.map { it and 0xff }.toList().reversed()
        out.write(0x80 or length.size)
        length.forEach(out::write)
    }
    out.write(content)
    return out.toByteArray()
}

private const val KEY_SETTING = "ade.app.private-key-path"
private const val PKCS1 = "RSA PRIVATE KEY"
private val PEM = Regex("-----BEGIN (RSA PRIVATE KEY|PRIVATE KEY)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----")

// version 0과 rsaEncryption(1.2.840.113549.1.1.1).
private val RSA_HEADER: ByteArray = byteArrayOf(
    0x02, 0x01, 0x00, 0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00,
)
