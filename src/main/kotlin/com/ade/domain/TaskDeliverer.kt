package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import java.time.temporal.ChronoUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 검증을 통과한 작업을 PR로 내보낸다. 단계마다 상태를 저장해, 어디까지 했는지 DB만 보고 알 수 있게 한다.
@Component
@ConditionalOnWorker
class TaskDeliverer(
    private val workspaceManager: WorkspaceManager,
    private val pullRequestWriter: PullRequestWriter,
    private val pullRequestOpener: PullRequestOpener,
    private val taskMover: TaskMover,
    private val attemptRejecter: AttemptRejecter,
    private val workspaceCleaner: WorkspaceCleaner,
    private val taskCanceler: TaskCanceler,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val fixGuard: FixGuard,
    private val fixFinisher: FixFinisher,
    private val outageWaiter: OutageWaiter,
    private val projectGate: ProjectGate,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // push하지 못하면 작업 공간을 지우지 않는다. agent가 고친 파일이 거기에만 있다.
    // noChange가 있으면 push하지 않는다. 작업 공간에 바뀐 파일이 있어도 검증이 만든 것이다.
    fun deliver(claimed: ClaimedTask, noChange: NoChange?) {
        val task: Task = claimed.task
        // 여기서부터는 취소를 받지 않는다. push한 뒤에는 PR을 닫으면 된다.
        if (!taskCanceler.close(task)) {
            taskMover.move(task, TaskStatus.CANCELED)
            return
        }
        val fix: TaskFix? = taskFixReader.findCurrent(task)
        var maker: AttemptId = claimed.attempt.id
        val pushed: String? = try {
            // push는 두 번 해도 commit이 둘 생기지 않는다.
            outageWaiter.run {
                requireWritable(task)
                if (noChange != null) {
                    null
                } else if (fix == null) {
                    workspaceManager.push(task, pullRequestWriter.title(task))
                } else {
                    // 있으면 앞에서 push하고 답을 받지 못했거나 저장하지 못했다. 그사이 PR이 끝났어도 한 일이다.
                    workspaceManager.findPushed(task, fix)?.also { maker = findMaker(claimed, it) }?.id ?: pushFix(task, fix)
                }
            }
        } catch (e: FixDroppedException) {
            log.info("고친 것을 push하지 않는다: task={}, {}", task.id.value, e.reason)
            workspaceCleaner.clean(fixFinisher.finish(task, FixResult.DROPPED))
            return
        } catch (_: ProjectBlockedException) {
            log.warn("프로젝트가 막혀 push하지 않는다: task={}", task.id.value)
            // 결과는 버리지 않는다. 권한을 되찾은 뒤 다시 맡기면 검증부터 이어 간다.
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.PROJECT_BLOCKED, ProjectBlockedException.REASON))
            return
        } catch (e: ChangeRejectedException) {
            log.warn("push하면 안 되는 것이 들어 있다: task={}", task.id.value, e)
            attemptRejecter.reject(claimed.task, TaskFailure(FailureCause.PUSH_REJECTED, e.reason))
            return
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("변경을 push하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.PUSH_FAILED, "변경을 push하지 못했습니다."))
            return
        }
        if (pushed != null) transactionTemplate.executeWithoutResult { taskAttemptRepository.savePushed(maker, pushed) }
        if (fix != null) {
            // PR은 이미 열려 있다.
            workspaceCleaner.clean(fixFinisher.finish(task, if (pushed != null) FixResult.PUSHED else FixResult.NO_CHANGES))
            return
        }
        val moved: Task = if (pushed != null) taskMover.move(task, TaskStatus.PUSHED) else taskMover.move(task, TaskStatus.NO_CHANGES, noChange = noChange ?: NOTHING_LEFT)
        // 결과는 GitHub에 있다. PR이 거절돼 FAILED가 된 뒤에 지우다 멈추면, 서버를 다시 켤 때 다시 쓸 결과로 보고 지우지 않는다.
        workspaceCleaner.clean(moved)
        if (pushed != null) pullRequestOpener.open(moved)
    }

    // 앞의 시도가 push하고 저장하기 전에 서버가 멈췄고, 다시 켠 뒤의 검증에서 떨어졌을 수 있다. 그때 PR에 든 것은 지금의 시도가 아니라 그 시도가 고친 것이다.
    private fun findMaker(claimed: ClaimedTask, pushed: PushedCommit): AttemptId =
        taskReader.readHistory(claimed.task.id).attempts
            .lastOrNull { it.fixNumber == claimed.task.fixNumber && it.status == AttemptStatus.SUCCEEDED && !it.startedAt.truncatedTo(ChronoUnit.SECONDS).isAfter(pushed.at) }?.id
            ?: claimed.attempt.id

    private fun pushFix(task: Task, fix: TaskFix): String? {
        fixGuard.requireOpen(task)
        return workspaceManager.push(task, pullRequestWriter.fixMessage(taskReader.readHistory(task.id), fix, merged = workspaceManager.findConflict(task) != null), fix)
    }

    // agent가 도는 사이에 저장소를 볼 권한을 잃었을 수 있다.
    private fun requireWritable(task: Task) {
        if (!projectGate.isWritable(task.repository)) throw ProjectBlockedException()
    }

    companion object {
        // 바뀐 파일은 있었는데 commit할 것이 없었다. 예: 줄바꿈만 바꿨고 저장소의 설정이 되돌린다.
        private val NOTHING_LEFT = NoChange(NoChangeResult.UNCONFIRMED, "agent가 파일을 고쳤지만 commit할 내용이 남지 않았습니다.")
    }
}
