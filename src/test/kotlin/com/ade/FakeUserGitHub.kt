package com.ade

import com.ade.domain.GitHubInstallation
import com.ade.domain.InstallationStatus
import com.ade.domain.UserGitHub
import com.ade.domain.UserRepository
import com.ade.domain.UserToken
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Primary

// 로그인한 사람이 볼 수 있는 설치를 정한다. @Import로 넣는다.
@Primary
@TestConfiguration
class FakeUserGitHub : UserGitHub {
    val installations: MutableList<GitHubInstallation> = CopyOnWriteArrayList()

    // 물어볼 때 받은 token.
    val usedTokens: MutableList<String> = CopyOnWriteArrayList()

    fun add(id: Long) {
        installations += GitHubInstallation(id, id, "account-$id", InstallationStatus.ACTIVE, mapOf("contents" to "write"))
    }

    override fun findInstallations(token: UserToken): List<GitHubInstallation> {
        usedTokens += token.value
        return installations
    }

    // 그 설치에서 보이는 저장소. 정하지 않은 설치는 볼 수 없다.
    val repositories: MutableMap<Long, List<UserRepository>> = ConcurrentHashMap()

    override fun findRepositories(token: UserToken, installationId: Long): List<UserRepository>? = repositories[installationId]
}
