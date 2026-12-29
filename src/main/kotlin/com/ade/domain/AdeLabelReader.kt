package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component

// 이슈에 붙어 있는 `ade` 라벨을 누가 언제 붙였는지 읽는다. 1분마다 묻지 않으려고, 이슈에 변화가 없으면 앞에서 읽은 것을 돌려준다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class AdeLabelReader(
    private val issueTracker: IssueTracker,
    private val clock: Clock,
) {
    private val known: MutableMap<Pair<ProjectId, Int>, Known> = ConcurrentHashMap()

    // 누가 붙였는지 찾지 못하면 null이다.
    fun read(repository: RepositoryRef, projectId: ProjectId, issue: OpenIssue): AdeLabel? {
        val key: Pair<ProjectId, Int> = projectId to issue.number
        val now: Instant = Instant.now(clock)
        known[key]?.takeIf { it.updatedAt == issue.updatedAt && (it.label != null || it.readAt.isAfter(now.minus(UNKNOWN_WAIT))) }?.let { return it.label }
        val label: AdeLabel? = issueTracker.findLabeler(repository, issue.number, IssueLabel.ADE)?.let {
            if (it.isServer) AdeLabel(by = null, it.at, isAllowed = true) else AdeLabel(it.login, it.at, isAllowed = issueTracker.canWrite(repository, it.login))
        }
        // GitHub의 시각은 초 단위다. 방금 바뀐 이슈는 같은 초에 라벨이 또 바뀌었을 수 있어 기억하지 않는다.
        if (issue.updatedAt.isBefore(now.minus(SETTLED))) known[key] = Known(issue.updatedAt, label, now)
        return label
    }

    // 더는 볼 필요가 없는 이슈를 잊는다.
    fun keepOnly(projectId: ProjectId, numbers: Set<Int>) {
        known.keys.removeIf { it.first == projectId && it.second !in numbers }
    }

    private class Known(val updatedAt: Instant, val label: AdeLabel?, val readAt: Instant)

    companion object {
        private val SETTLED: Duration = Duration.ofMinutes(1)

        // 누가 붙였는지 찾지 못한 이슈를 다시 읽기까지. GitHub가 잠깐 빈 목록을 줬을 수 있다.
        private val UNKNOWN_WAIT: Duration = Duration.ofMinutes(10)
    }
}

class AdeLabel(
    // 라벨을 붙인 사람의 GitHub 이름. ADE가 붙였으면 null이다.
    val by: String?,
    // GitHub의 시각이다.
    val at: Instant,
    // 저장소에 쓸 수 있는 사람이나 ADE가 붙였다.
    val isAllowed: Boolean,
)
