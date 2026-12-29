package com.ade.application

import com.ade.domain.ActivityReader
import com.ade.domain.AutoMergeReader
import com.ade.domain.CheckProgressReader
import com.ade.domain.FiledIssues
import com.ade.domain.GoalGate
import com.ade.domain.IssueTitles
import com.ade.domain.ProjectGate
import com.ade.domain.PullRequestReader
import com.ade.domain.RecordAccess
import com.ade.domain.RetryPreviewReader
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFixReader
import com.ade.domain.TaskHistory
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.TaskSummaryReader
import com.ade.domain.Viewer
import com.ade.domain.WaitReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 작업과 그 시도, 기다리는 이유, 연 PR과 그것을 고친 기록, 자동 병합의 진행, 사람에게 물은 것, 다시 맡기면 어떻게 되는지, 지금 도는 agent가 마지막으로 한 일, 지금 실행하는 검증, 발견해 이슈로 등록하는 문제의 조회.
@Service
class GetTask(
    private val recordAccess: RecordAccess,
    private val taskReader: TaskReader,
    private val waitReader: WaitReader,
    private val pullRequestReader: PullRequestReader,
    private val taskFixReader: TaskFixReader,
    private val autoMergeReader: AutoMergeReader,
    private val issueTitles: IssueTitles,
    private val taskSummaryReader: TaskSummaryReader,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val retryPreviewReader: RetryPreviewReader,
    private val activityReader: ActivityReader,
    private val checkProgressReader: CheckProgressReader,
    private val filedIssues: FiledIssues,
) {
    @Transactional(readOnly = true)
    fun execute(id: TaskId, viewer: Viewer? = null): TaskDetail {
        recordAccess.requireVisible(viewer, id)
        val history: TaskHistory = taskReader.readHistory(id)
        return TaskDetail(
            history, waitReader.find(history), pullRequestReader.find(id), taskFixReader.findAll(id), autoMergeReader.find(history.task), issueTitles.findAll(listOf(history.task))[id],
            taskSummaryReader.readTurn(id), projectGate.findHold(history.task.repository),
            goalGate.isPlanOver(history.task), retryPreviewReader.find(history), activityReader.find(id), checkProgressReader.find(id), filedIssues.findAll(id),
        )
    }
}
