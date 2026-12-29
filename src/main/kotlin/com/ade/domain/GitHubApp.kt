package com.ade.domain

// GitHub App을 설치한 계정 하나.
class GitHubInstallation(
    // GitHub의 숫자 id.
    val id: Long,
    val accountId: Long,
    val accountLogin: String,
    val status: InstallationStatus,
    // 받은 권한. 예: contents -> write
    val permissions: Map<String, String>,
)

enum class InstallationStatus {
    ACTIVE,
    // 계정의 주인이나 GitHub가 멈췄다.
    SUSPENDED,
    // 지웠다.
    REMOVED,
}

// GitHub의 저장소. id는 이름이 바뀌어도 같다.
class GitHubRepository(
    val id: Long,
    val installationId: Long,
    // 지금의 "owner/name".
    val name: String,
    val defaultBranch: String,
    val isPrivate: Boolean,
)

// App으로서 부르는 GitHub API. 호출은 storage의 구현이 한다. GitHub에 닿지 않으면 GitHubUnavailableException이다.
interface GitHubApp {
    // App의 지금 이름. App의 주소(github.com/apps/<slug>)와 봇 계정의 이름(<slug>[bot])에 쓰인다.
    fun readSlug(): String

    // 지금 있는 설치 모두. 멈춘 것도 든다.
    fun findInstallations(): List<GitHubInstallation>

    // 지웠거나 이 App의 것이 아니면 null이다.
    fun findInstallation(id: Long): GitHubInstallation?

    // 그 설치가 볼 수 있는 저장소 모두. 멈춘 설치면 IllegalStateException이다.
    fun findRepositories(installationId: Long): List<GitHubRepository>

    companion object {
        // 서버가 하는 일에 필요한 것만 받는다: 이슈와 댓글, clone과 push, PR, CI의 로그. GitHub의 App 설정에도 똑같이 적는다(docs/running.md).
        val PERMISSIONS: Map<String, String> = mapOf("metadata" to "read", "contents" to "write", "issues" to "write", "pull_requests" to "write", "actions" to "read")
    }
}

// 로그인한 사람으로서 부르는 GitHub API. token이 거절당하면 LoginExpiredException, GitHub에 닿지 않으면 GitHubUnavailableException이다.
interface UserGitHub {
    // 그 사람이 볼 수 있는 이 App의 설치.
    fun findInstallations(token: UserToken): List<GitHubInstallation>

    // 그 설치에서 그 사람이 볼 수 있는 저장소. 그 설치를 볼 수 없으면 null이다.
    fun findRepositories(token: UserToken, installationId: Long): List<UserRepository>?
}

class UserRepository(
    val repository: GitHubRepository,
    // 그 사람이 저장소의 관리자인지. 관리자만 등록할 수 있다.
    val isAdmin: Boolean,
)

// 다시 로그인해야 한다.
class LoginExpiredException : RuntimeException()

// 저장소를 볼 권한을 잃었거나, 설치가 멈췄거나 지워졌다. 기다려도 되지 않는다.
class RepositoryAccessLostException(val reason: String) : IllegalStateException(reason)
