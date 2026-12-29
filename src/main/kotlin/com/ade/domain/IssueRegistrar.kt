package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.FiledIssueRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 화면에서 적은 이슈를 등록할 것으로 적는다. GitHub에 만드는 것은 IssueFiler가 한다.
@Component
@ConditionalOnAppMode
class IssueRegistrar(
    private val filedIssueRepository: FiledIssueRepository,
    private val filedIssueWriter: FiledIssueWriter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // after는 저장과 한 트랜잭션에서 한다. 여기서 예외가 나면 이슈도 저장하지 않는다.
    fun register(viewer: Viewer, project: Project, title: String, body: String, after: (FiledIssue) -> Unit): FiledIssue {
        // 사람이 적은 것을 말없이 자르지 않는다.
        if (title.trim().length > IssueDraft.MAX_TITLE_LENGTH || body.trim().length > IssueDraft.MAX_BODY_LENGTH || !isWellFormed(title) || !isWellFormed(body)) throw InvalidIssueDraftException()
        val draft: IssueDraft = filedIssueWriter.draft(title, body) ?: throw InvalidIssueDraftException()
        val issue: FiledIssue = FiledIssue.of(project.id, draft, IssueSource.Screen(viewer.userId, viewer.login), depth = 0, Instant.now(clock))
        transactionTemplate.executeWithoutResult {
            filedIssueRepository.append(issue)
            after(issue)
        }
        return issue
    }
}
