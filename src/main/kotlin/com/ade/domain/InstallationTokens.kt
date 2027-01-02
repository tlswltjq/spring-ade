package com.ade.domain

import com.ade.ConditionalOnAppMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import org.springframework.stereotype.Component

// GitHub App의 설치가 저장소 하나에 쓰는 token. 길이나 모양은 GitHub가 바꿀 수 있어 보지 않는다.
class InstallationToken(
    val value: String,
    val expiresAt: Instant,
) {
    init {
        // header에 넣을 수 없는 값이면 HTTP client가 그 값을 담은 예외를 던진다.
        require(isHeaderValue(value)) { "GitHub가 준 token에 header에 넣을 수 없는 글자가 있습니다." }
    }

    override fun toString(): String = "InstallationToken(expiresAt=$expiresAt)"
}

interface InstallationTokenIssuer {
    // 그 저장소만 쓸 수 있는 token을 새로 받는다. GitHub에 닿지 않으면 GitHubUnavailableException, 설치나 저장소를 쓸 수 없으면 RepositoryAccessLostException이다.
    fun issue(installationId: Long, repositoryId: Long, checks: Boolean = false): InstallationToken
}

// 받은 token을 저장소마다 하나씩 memory에 둔다. 서버를 끄면 잊는다.
@Component
@ConditionalOnAppMode
class InstallationTokens(
    private val issuer: InstallationTokenIssuer,
    private val clock: Clock,
) {
    private val slots: MutableMap<Key, Slot> = ConcurrentHashMap()

    fun get(installationId: Long, repositoryId: Long, checks: Boolean = false): String {
        val slot: Slot = slots.computeIfAbsent(Key(installationId, repositoryId, checks)) { Slot() }
        slot.findFresh()?.let { return it }
        // 함께 물어도 한 번만 받는다. 나머지는 기다렸다가 같은 것을 쓴다. 서버가 멈추는 중이면 기다리지 않고 InterruptedException을 던진다.
        slot.lock.lockInterruptibly()
        try {
            slot.findFresh()?.let { return it }
            return issuer.issue(installationId, repositoryId, checks).also { slot.token.set(it) }.value
        } finally {
            slot.lock.unlock()
        }
    }

    // GitHub가 거절한 token을 버린다. 그사이 다른 곳에서 새것을 받아 두었으면 그것은 남긴다.
    fun discard(value: String) = slots.values.forEach { slot ->
        val token: InstallationToken? = slot.token.get()
        if (token?.value == value) slot.token.compareAndSet(token, null)
    }

    private data class Key(val installationId: Long, val repositoryId: Long, val checks: Boolean)

    private inner class Slot {
        val lock = ReentrantLock()
        val token = AtomicReference<InstallationToken?>()

        fun findFresh(): String? = token.get()?.takeIf { Instant.now(clock).isBefore(it.expiresAt.minus(EARLY)) }?.value
    }

    companion object {
        // 끝나기 전에 미리 바꾼다. git의 명령 하나가 10분까지 걸리고(GitClones), 그사이에 token이 끝나면 안 된다.
        private val EARLY: Duration = Duration.ofMinutes(10)
    }
}
