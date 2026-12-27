package com.ade.domain

import org.springframework.web.util.UriUtils

// 사람이 browser로 여는 GitHub의 주소. 화면의 link에 쓴다. url은 설정 ade.github.git-url이다(AdeConfiguration).
class GitHubSite(
    private val url: String,
) {
    fun repository(repo: String): String = "$url/$repo"

    // 저장소의 관리자만 열 수 있다.
    fun repositorySettings(repo: String): String = "$url/$repo/settings"

    fun issue(repo: String, number: Int): String = "$url/$repo/issues/$number"

    fun pullRequest(repo: String, number: Int): String = "$url/$repo/pull/$number"

    fun commit(repo: String, commit: String): String = "$url/$repo/commit/$commit"

    fun file(repo: String, commit: String, path: String): String =
        "$url/$repo/blob/$commit/${path.split('/').joinToString("/") { UriUtils.encodePathSegment(it, Charsets.UTF_8) }}"
}
