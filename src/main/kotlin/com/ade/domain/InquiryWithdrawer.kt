package com.ade.domain

import com.ade.storage.InquiryRepository
import com.ade.storage.ReplyRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 답이 필요 없어진 질문을 거두고, 질문을 단 곳에 그렇다고 남긴다. 물은 일을 끝내는 트랜잭션 안에서 부른다.
@Component
class InquiryWithdrawer(
    private val inquiryRepository: InquiryRepository,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
) {
    fun withdraw(subject: InquirySubject, now: Instant) {
        val open: List<InquiryId> = inquiryRepository.lockOpen(subject)
        inquiryRepository.withdraw(open, now)
        open.mapNotNull { inquiryRepository.find(it) }.forEach { inquiry ->
            if (inquiry.issueNumber != null) replyRepository.append(Reply.of(inquiry.repository, inquiry.issueNumber, pullRequestWriter.inquiryWithdrawn(inquiry), now))
        }
    }
}
