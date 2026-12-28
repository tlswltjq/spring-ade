package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 병합 전 리뷰를 끝낸 agent의 답을 읽어 저장한다. 병합하거나, 고치게 하거나, 사람에게 넘기는 것은 AutoMerger가 다음에 PR을 볼 때 한다.
@Component
@ConditionalOnWorker
class MergeReviewRecorder(
    private val taskReader: TaskReader,
    private val fixFinisher: FixFinisher,
    private val workspaceCleaner: WorkspaceCleaner,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // agent가 파일을 바꿨어도 검증하거나 push하지 않고 버린다.
    fun record(task: Task) {
        val verdict: MergeVerdict = MergeVerdict.read(taskReader.readHistory(task.id).attempts.last().finalResponse)
        // 통과시켰지만 등급이 없으면 병합할지 사람이 정할지 알 수 없다. 다시 리뷰하면 적을 수 있다.
        val isUngraded: Boolean = verdict.result == FixResult.APPROVED && verdict.grade == null
        val result: FixResult = when {
            isUngraded -> FixResult.HELD
            // 넘긴 것으로 적어, 다시 리뷰해 낮은 등급이 나와도 앞에서 넘긴 것을 잊지 않게 한다. 목표의 PR은 사람이 목표로 시킨 것이라 등급만 적는다.
            verdict.result == FixResult.APPROVED && verdict.grade?.needsPerson == true && task.goalId == null -> FixResult.ESCALATED
            else -> verdict.result
        }
        log.info("병합 전 리뷰를 마쳤다: task={}, 답={}, 등급={}, 결과={}", task.id.value, verdict.result, verdict.grade, result)
        val report: String = when {
            isUngraded -> "${FixResult.REVIEW_REPEATABLE} $UNGRADED\n\n${verdict.report}"
            // 끝내지 못한 리뷰는 글의 처음으로 가린다(TaskFix.isReviewUnfinished). 리뷰어의 답을 그것으로 읽어 다시 묻지 않는다.
            verdict.report.startsWith(FixResult.REVIEW_UNFINISHED) -> "리뷰어의 답: ${verdict.report}"
            else -> verdict.report
        }
        workspaceCleaner.clean(fixFinisher.finish(task, result, report, verdict.grade))
    }

    companion object {
        private const val UNGRADED = "리뷰어가 병합해도 된다고 했지만 등급을 정해 둔 모양대로 적지 않았습니다."
    }
}
