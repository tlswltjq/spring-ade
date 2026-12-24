package com.ade.application

import com.ade.domain.PullRequestReader
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFixReader
import com.ade.domain.TaskHistory
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.WaitReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 작업과 그 시도, 기다리는 이유, 연 PR과 CI 실패를 고친 기록 조회.
@Service
class GetTask(
    private val taskReader: TaskReader,
    private val waitReader: WaitReader,
    private val pullRequestReader: PullRequestReader,
    private val taskFixReader: TaskFixReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: TaskId): TaskDetail {
        val history: TaskHistory = taskReader.readHistory(id)
        return TaskDetail(history, waitReader.find(history), pullRequestReader.find(id), taskFixReader.findAll(id))
    }
}
