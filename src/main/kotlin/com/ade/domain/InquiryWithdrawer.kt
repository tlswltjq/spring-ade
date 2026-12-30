package com.ade.domain

import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ReplyRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 답이 필요 없어진 질문을 거두고, 질문을 단 곳에 그렇다고 남긴다. 물은 일을 끝내는 트랜잭션 안에서 부른다.
@Component
class InquiryWithdrawer(
    private val inquiryRepository: InquiryRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
) {
    // 부르는 쪽이 이유를 따로 알리면 notifies를 끈다.
    fun withdraw(subject: InquirySubject, now: Instant, notifies: Boolean = true) {
        val open: List<InquiryId> = inquiryRepository.lockOpen(subject)
        inquiryRepository.withdraw(open, now)
        if (notifies) open.mapNotNull { inquiryRepository.find(it) }.forEach { inquiry ->
            if (inquiry.issueNumber != null) replyRepository.append(Reply.of(inquiry.repository, inquiry.issueNumber, pullRequestWriter.inquiryWithdrawn(inquiry), now))
        }
    }

    // 이슈를 분류하다가 물은 것이 있으면 거둔다. 사람이 이미 맡긴 이슈면 답을 기다리지 않는다.
    fun withdrawTriage(repository: RepositoryRef, issueNumber: Int, now: Instant) {
        repository.projectId?.let { issueTriageRepository.findByIssue(it, issueNumber) }?.let { withdraw(InquirySubject.Triage(it.id), now) }
    }
}
