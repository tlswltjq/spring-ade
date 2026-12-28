package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 병합 전 리뷰를 끝낸 agent의 답을 읽어 저장한다. 병합하거나 사람에게 넘기는 것은 AutoMerger가 다음에 PR을 볼 때 한다.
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
        log.info("병합 전 리뷰를 마쳤다: task={}, 병합해도 됨={}", task.id.value, verdict.approved)
        // 끝내지 못한 리뷰는 글의 처음으로 가린다(TaskFix.isReviewUnfinished). 리뷰어의 답을 그것으로 읽어 다시 묻지 않는다.
        val report: String = if (verdict.report.startsWith(FixResult.REVIEW_UNFINISHED)) "리뷰어의 답: ${verdict.report}" else verdict.report
        workspaceCleaner.clean(fixFinisher.finish(task, if (verdict.approved) FixResult.APPROVED else FixResult.HELD, report))
    }
}
