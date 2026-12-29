package com.ade.domain

import com.ade.storage.FiledIssueRepository
import org.springframework.stereotype.Component

// ADE가 등록한 이슈를 읽는다. 설정 파일에 적은 저장소(ade.mode=local)에는 하나도 없다.
@Component
class FiledIssues(
    private val filedIssueRepository: FiledIssueRepository,
) {
    // 그 번호가 화면이나 작업에서 등록한 이슈면 그것. 어디에서 등록했고 몇 단계째인지 들어 있다.
    fun find(repository: RepositoryRef, number: Int): FiledIssue? = repository.projectId?.let { filedIssueRepository.findByNumber(it, number) }

    // 그 작업에서 발견한 것. 등록하지 못했거나 같은 이슈가 있던 것도 든다.
    fun findAll(taskId: TaskId): List<FiledIssue> = filedIssueRepository.findAll(taskId)
}
