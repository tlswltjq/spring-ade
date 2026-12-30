package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import com.ade.storage.NeedsHumanRepository
import org.springframework.stereotype.Component

// 사람이 이슈의 질문에 답하고 needs-human 라벨을 뗐지만 아직 읽지 않은 답이 있는지 본다. 읽는 것은 NeedsHumanKeeper다.
// 그 사이에 작업이나 목표를 시작하면 질문을 거둬 답을 잃는다. 읽고 나면 질문이 끝나거나 라벨이 다시 붙어, 오래 기다리지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class UnreadAnswers(
    private val inquiryRepository: InquiryRepository,
    private val needsHumanRepository: NeedsHumanRepository,
) {
    // labels는 지금 GitHub에서 읽은 그 이슈의 라벨이다.
    fun isLeft(repository: RepositoryRef, number: Int, labels: Set<String>): Boolean =
        repository.projectId != null && labels.none { IssueLabel.NEEDS_HUMAN.matches(it) } && needsHumanRepository.isExpected(repository.projectId, number) &&
            inquiryRepository.findAll(repository, number).any { it.isOpen && it.subject is InquirySubject.Triage }
}
