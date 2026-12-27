package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.IssueTitleRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 작업을 맡긴 이슈 가운데 제목을 모르는 것을 GitHub에서 읽어 적는다. 화면에서 이슈를 골라 맡긴 것은 그 화면이 이미 적었다. 여기서는 댓글과 API로 맡긴 것과 옛 작업을 채운다.
@Component
@ConditionalOnWorker
class IssueTitleCollector(
    private val projectCatalog: ProjectCatalog,
    private val issueTitleRepository: IssueTitleRepository,
    private val issueTitles: IssueTitles,
    private val issueList: IssueList,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun collectAll() = projectCatalog.findReady().forEach {
        try {
            collect(it.ref)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("이슈의 제목을 읽지 못했다. 나중에 다시 한다: repo={}, {}", it.name, e.toString())
        }
    }

    private fun collect(repository: RepositoryRef) = issueTitleRepository.findUnknown(repository, retryBefore = Instant.now(clock).minus(RETRY), MAX_READS).forEach { number ->
        val issue: ListedIssue? = issueList.find(repository, number)
        if (issue == null) issueTitles.rememberMissing(repository, number) else issueTitles.remember(repository, listOf(issue))
    }

    companion object {
        // 저장소마다 한 번에 이만큼만 읽는다. 옛 작업이 많아도 GitHub의 호출 한도를 한꺼번에 쓰지 않는다.
        private const val MAX_READS = 20

        // 저장소의 이름이 바뀐 동안에도 이슈가 없다고 나온다. 조금 뒤에 다시 찾는다.
        private val RETRY: Duration = Duration.ofHours(1)
    }
}
