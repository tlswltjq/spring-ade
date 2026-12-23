package com.ade.application

import com.ade.domain.Submission
import com.ade.domain.TargetRepositories
import com.ade.domain.TargetRepository
import com.ade.domain.TaskSubmitter
import org.springframework.stereotype.Service

// 기능: 작업 접수. 저장소와 이슈 번호를 받아 작업을 queue에 넣는다.
@Service
class SubmitTask(
    private val targetRepositories: TargetRepositories,
    private val taskSubmitter: TaskSubmitter,
) {
    fun execute(repo: String, issueNumber: Int): Submission {
        val repository: TargetRepository = targetRepositories.get(repo)
        return taskSubmitter.submit(repository, issueNumber)
    }
}
