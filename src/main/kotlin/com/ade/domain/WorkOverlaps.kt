package com.ade.domain

import com.ade.storage.WorkOverlapRepository
import org.springframework.stereotype.Component

// 이슈에 새 작업을 맡기면 같은 일을 또 할 수 있는, 이미 맡긴 일을 찾는다. 화면과 API, 이슈의 댓글이 모두 이것으로 판단한다.
// 막는 것이 아니라 모르고 맡기지 않게 하는 것이다. 보고도 맡기겠다고 하면 맡긴다. Goal이 스스로 맡기는 것과 분석의 제안을 고른 것은 보지 않는다.
@Component
class WorkOverlaps(
    private val workOverlapRepository: WorkOverlapRepository,
) {
    // 이슈 전체에 맡길 때 겹치는 것. 어느 범위로 맡겨도 이보다 많지 않다. 이슈마다 먼저 맡긴 것부터고, 없는 이슈는 나오지 않는다.
    fun findAll(repository: RepositoryRef, issueNumbers: List<Int>): Map<Int, List<WorkOverlap>> = workOverlapRepository.findAll(repository, issueNumbers).groupBy { it.issueNumber }

    // 새로 저장한 작업(task)과 겹치는 것 가운데 보지 않은 것이 있으면 WorkOverlapException이다. seen은 사람이 본 것의 mark다.
    // 접수하는 트랜잭션에서 저장한 바로 뒤에 부른다(TaskSubmitter의 onCreated). 화면을 연 뒤에 생긴 것까지 보고, 겹치면 저장도 되돌린다.
    // ade.mode=app에서는 접수가 프로젝트마다 하나씩이라 함께 온 것도 놓치지 않는다. local에는 잠글 것이 없어, 범위가 다른 두 요청이 똑같은 때에 오면 둘 다 맡는다.
    fun requireSeen(task: Task, seen: Set<String>) {
        val overlaps: List<WorkOverlap> = findOthers(task)
        if (overlaps.any { it.mark !in seen }) throw WorkOverlapException(overlaps)
    }

    // 댓글을 쓴 사람은 무엇이 있는지 보았다고 할 수 없다. 병합된 것은 이미 들어간 코드라 막지 않는다. 부르는 곳은 위와 같다.
    fun requireNoneOpen(task: Task) {
        val open: List<WorkOverlap> = findOpen(task)
        if (open.isNotEmpty()) throw WorkOverlapException(open)
    }

    // 이 작업 말고 아직 끝나지 않은 일. 그 이슈에 댓글로 다시 시키면 이것 때문에 맡지 않는다.
    fun findOpen(task: Task): List<WorkOverlap> = findOthers(task).filter { it.kind != OverlapKind.MERGED }

    // 그 이슈에 맡긴, 아직 끝나지 않은 일.
    fun findOpen(repository: RepositoryRef, issueNumber: Int): List<WorkOverlap> = findAll(repository, listOf(issueNumber))[issueNumber].orEmpty().filter { it.kind.isBlocking && it.kind != OverlapKind.MERGED }

    // 이 분석의 제안을 맡길 때 함께 알 것. 이 분석의 제안으로 만든 작업은 알고 맡긴 것이라 뺀다.
    fun findOpen(record: AnalysisRecord): List<WorkOverlap> {
        val own: Set<String> = record.proposals.mapNotNull { it.decision?.taskId?.value }.toSet() + record.analysis.id.value
        return with(record.analysis) { findOpen(repository, issueNumber) }.filter { it.id !in own }
    }

    // 이 작업 말고 같은 일을 했거나 하는 것. 병합된 것도 있다.
    // 앞의 작업(after)은 그 뒤에 시작하라고 했으므로 이미 알고 맡기는 것이다.
    fun findOthers(task: Task): List<WorkOverlap> =
        findAll(task.repository, listOf(task.issueNumber))[task.issueNumber].orEmpty().filter { it.kind.isBlocking && it.overlaps(task.scope) && it.id != task.id.value && task.after.none { prior -> prior.value == it.id } }
}

// 이미 맡긴 일 하나.
class WorkOverlap(
    // 작업이나 분석의 id.
    val id: String,
    val issueNumber: Int,
    val kind: OverlapKind,
    // 맡은 범위. null은 이슈 전체다. 제안이면 여럿일 수 있다.
    val scopes: Set<String?>,
    // PR이 있을 때만 있다.
    val pullRequestNumber: Int?,
    // 진행 중인 작업이다. 연 PR을 고치는 중이면 PULL_REQUEST이면서 진행 중이다.
    val isActive: Boolean,
) {
    // 무엇을 보았는지 적는 값. 같은 작업이라도 그사이 PR을 열었으면 다르다.
    val mark: String get() = "$id:$kind"

    // 이슈 전체를 맡은 작업이 진행 중이다. 범위를 적지 않으면 새로 만들지 않고 그 작업에 잇거나 거절한다(TaskSubmitter).
    val takesWholeIssue: Boolean get() = isActive && scopes == setOf(null)

    fun overlaps(scope: String?): Boolean = scope == null || null in scopes || scope in scopes
}

enum class OverlapKind {
    // 끝나지 않았고 PR이 열려 있지 않은 작업.
    TASK,
    // PR이 열려 있다. 고치다 실패했거나 취소했어도 PR은 병합할 수 있다.
    PULL_REQUEST,
    MERGED,
    // 분석하고 있다.
    ANALYSIS,
    // 사람이 아직 정하지 않은 제안이 있다.
    PROPOSALS,
    // 제안 없이 질문만 낸 분석이 사람의 답을 기다린다. 화면에 보여 주기만 한다. 작업을 맡기면 그 분석은 더 기다리지 않아(AnswerState), 일이 둘이 되지 않는다.
    QUESTIONS;

    val isBlocking: Boolean get() = this != QUESTIONS
}

// 이미 맡긴 일과 겹치는데, 맡기는 사람이 그것을 보았는지 알 수 없다. overlaps는 본 것까지 모두다.
class WorkOverlapException(val overlaps: List<WorkOverlap>) : RuntimeException()
