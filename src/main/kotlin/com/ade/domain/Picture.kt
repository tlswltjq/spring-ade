package com.ade.domain

import java.net.URI
import java.util.Base64

// 사람이 이슈나 PR의 글에 붙인 그림. prompt와 함께 agent와 모델에 넘긴다.
class Picture(
    // prompt에 적은 번호. 1부터다.
    val number: Int,
    val type: PictureType,
    val bytes: ByteArray,
) {
    val label: String get() = "그림 $number"

    fun base64(): String = Base64.getEncoder().encodeToString(bytes)
}

// Claude와 Codex가 모두 받는 형식.
enum class PictureType(val mediaType: String) {
    PNG("image/png"),
    JPEG("image/jpeg"),
    GIF("image/gif"),
    WEBP("image/webp"),
    ;

    companion object {
        // 이름이 아니라 내용의 첫 부분으로 가린다. 넘길 수 없는 형식이면 null이다.
        fun of(bytes: ByteArray): PictureType? {
            val start = String(bytes, 0, minOf(bytes.size, 12), Charsets.ISO_8859_1)
            return when {
                start.startsWith("\u0089PNG\r\n\u001A\n") -> PNG
                start.startsWith("\u00FF\u00D8\u00FF") -> JPEG
                start.startsWith("GIF87a") || start.startsWith("GIF89a") -> GIF
                start.startsWith("RIFF") && start.endsWith("WEBP") -> WEBP
                else -> null
            }
        }
    }
}

// prompt에 붙일 그림과, 그것을 설명하는 글.
class AttachedPictures(
    val pictures: List<Picture>,
    // 글에 그림이 없었으면 비어 있다.
    private val note: String,
) {
    // 설명은 모든 글의 뒤에 둔다. 그림이 그 뒤에 이어진다.
    fun describeAfter(prompt: String): String = if (note.isEmpty()) prompt else "$prompt\n\n$note"

    companion object {
        val NONE = AttachedPictures(emptyList(), "")
    }
}

// GitHub에 붙인 그림을 읽는다. 구현은 storage에 둔다.
interface GitHubPictures {
    // ids의 그림을 잠깐 받을 수 있는 주소. 이슈와 PR의 글에서 찾는다. 저장소에 권한이 없는 사람이 쓴 댓글에서는 찾지 않는다. 찾지 못한 것은 빠진다.
    // pullRequest는 PR의 번호다.
    fun locate(repository: RepositoryRef, issue: Int, pullRequest: Int?, ids: Set<String>): Map<String, URI>

    // locate가 알려 준 주소에서 받는다. limit보다 크면 limit보다 한 byte 많은 데서 그친다. 받지 못하면 RuntimeException을 던진다.
    fun download(address: URI, limit: Int): ByteArray
}
