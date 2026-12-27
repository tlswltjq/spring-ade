package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.RestorationRepository
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 백업에서 되살린 작업이 그사이 PR을 열었는지 GitHub에서 확인한다. 있으면 그 PR을 잇고, 없으면 FAILED로 끝내 사람이 다시 맡기게 한다.
@Component
@ConditionalOnWorker
class RestoredTaskChecker(
    private val restorationRepository: RestorationRepository,
    private val taskReader: TaskReader,
    private val pullRequests: PullRequests,
    private val pullRequestLinker: PullRequestLinker,
    private val taskMover: TaskMover,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // GitHub에 닿지 않으면 그대로 두고 다음에 다시 한다. 그동안 그 작업은 꺼내지 않는다(TaskSql).
    fun check() = restorationRepository.findUnconfirmed().forEach {
        try {
            check(taskReader.read(it))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("되살린 작업이 연 PR을 찾지 못했다. 나중에 다시 한다: task={}, {}", it.value, e.toString())
        }
    }

    private fun check(task: Task) {
        // 막힌 프로젝트면 GitHub에 물을 수 없다. PR이 없는 것으로 보고 끝내지 않고 그대로 둔다.
        if (task.status == TaskStatus.QUEUED && !projectGate.isWritable(task.repository)) return
        // 확인하기 전에 사람이 취소했으면 할 것이 없다. 다시 맡기면 꺼낼 때 PR을 찾는다(TaskPreparer).
        var prUrl: String? = null
        var reason: String = RestorationSettler.UNKNOWN
        // Goal을 나누는 작업은 PR을 열지 않는다. 같은 이름의 branch로 연 PR이 있어도 이 작업의 것이 아니다.
        if (task.status == TaskStatus.QUEUED && task.kind != TaskKind.PLAN) {
            try {
                prUrl = pullRequests.find(task)
            } catch (e: IllegalStateException) {
                // 저장소가 없어졌거나 token에 권한이 없다. 다시 물어도 같다.
                reason = "서버의 기록을 백업에서 되살렸는데, 그사이 PR을 열었는지 확인하지 못했습니다. ${e.message}"
            }
        }
        transactionTemplate.executeWithoutResult {
            when {
                task.status != TaskStatus.QUEUED -> {}
                prUrl != null -> pullRequestLinker.link(task, prUrl)
                else -> taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.RESTORED, reason))
            }
            restorationRepository.removeUnconfirmed(task.id)
        }
        log.info("되살린 작업을 확인했다: task={}, pr={}", task.id.value, prUrl ?: "없음")
    }
}
