package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// push한 작업(PUSHED)의 PR을 연다. 필요한 것은 모두 DB와 GitHub에 있어, 서버가 멈췄다 켜진 뒤에도 같은 일을 다시 할 수 있다.
@Component
@ConditionalOnWorker
class PullRequestOpener(
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val pullRequests: PullRequests,
    private val pullRequestWriter: PullRequestWriter,
    private val issueTitles: IssueTitles,
    private val pullRequestLinker: PullRequestLinker,
    private val attemptRejecter: AttemptRejecter,
    private val workspaceCleaner: WorkspaceCleaner,
    private val cancelSignals: CancelSignals,
    private val projectGate: ProjectGate,
    private val projectRepository: ProjectRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // PR을 여는 중에 서버가 멈췄거나 GitHub에 닿지 않아 남은 작업을 모두 처리한다.
    // 신호가 열려 있으면 그 작업을 맡은 worker가 지금 PR을 여는 중이다. 신호를 본 뒤에 상태를 다시 읽어, 그사이 다 연 작업도 건너뛴다.
    fun openPending() = taskRepository.find(TaskStatus.PUSHED).filter { cancelSignals.find(it.id) == null && taskReader.read(it.id).status == TaskStatus.PUSHED }.forEach {
        // push한 뒤 지우기 전에 서버가 멈췄으면 남아 있다. 지운 뒤에 연다(TaskDeliverer와 같은 순서).
        workspaceCleaner.clean(it)
        open(it)
    }

    // GitHub에 닿지 않으면 PUSHED로 두고 다음에 다시 한다.
    fun open(pushed: Task) {
        // 막힌 프로젝트면 권한을 되찾을 때까지 PUSHED로 둔다.
        if (!projectGate.isWritable(pushed.repository)) return
        val prUrl: String = try {
            findOrOpen(pushed)
        } catch (e: PullRequestRejectedException) {
            log.error("GitHub가 PR을 거절했다: task={}", pushed.id.value, e)
            val reason = "GitHub가 PR을 거절했습니다(${e.reason}). 변경은 브랜치 ${pushed.branchName}에 푸시되어 있습니다."
            attemptRejecter.reject(pushed, TaskFailure(FailureCause.PULL_REQUEST_REJECTED, reason))
            return
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("PR을 열지 못했다. 나중에 다시 한다: task={}", pushed.id.value, e)
            return
        }
        pullRequestLinker.link(pushed, prUrl)
    }

    private fun findOrOpen(task: Task): String {
        pullRequests.find(task)?.let { return it }
        try {
            return pullRequests.open(task, pullRequestWriter.title(task, issueTitles.find(task)), pullRequestWriter.body(taskReader.readHistory(task.id), closesIssue(task)))
        } catch (e: PullRequestRejectedException) {
            // 응답을 받지 못한 앞의 요청이 방금 처리됐을 수 있다. GitHub는 같은 branch의 열린 PR을 둘 만들지 않는다.
            return pullRequests.find(task) ?: throw e
        }
    }

    // `ade` 라벨로 시작한 작업은 이슈 전체를 맡는다. GitHub는 기본 브랜치에 병합할 때만 이슈를 닫는다.
    private fun closesIssue(task: Task): Boolean {
        val projectId: ProjectId = task.projectId ?: return false
        return task.scope == null && issueAssignmentRepository.findByTask(task.id) != null && projectRepository.find(projectId)?.repository?.defaultBranch == task.baseBranch
    }
}
