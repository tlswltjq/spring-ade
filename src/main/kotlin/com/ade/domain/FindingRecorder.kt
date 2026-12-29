package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GoalRepository
import com.ade.storage.IssueAssignmentRepository
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

// agent가 응답에 적은, 맡은 일과 관계없는 문제(AgentFinding)를 읽어 등록할 이슈로 적는다. GitHub에 만드는 것은 IssueFiler가 이어서 한다.
// 시도를 저장하는 트랜잭션에서 함께 적는다. 도중에 서버가 멈춰도 빠뜨리거나 두 번 적지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class FindingRecorder(
    private val filedIssueRepository: FiledIssueRepository,
    private val goalRepository: GoalRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val filedIssueWriter: FiledIssueWriter,
    private val jsonMapper: JsonMapper,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 앞으로 더 등록할 수 있는 수. 고치기와 리뷰, 다시 한 시도까지 합쳐 작업 하나에서 센다. 같은 이슈가 있어 등록하지 않은 것은 세지 않는다.
    fun countRemaining(task: Task): Int = if (task.kind == TaskKind.PLAN) 0 else countRemaining(filedIssueRepository.findAll(task.id))

    private fun countRemaining(recorded: List<FiledIssue>): Int = (MAX_PER_TASK - recorded.count { it.status != FiledIssueStatus.DUPLICATE }).coerceAtLeast(0)

    // 끝난 시도의 응답에서 찾은 문제를 적고, 그것을 뺀 응답을 돌려준다. 응답은 PR의 본문과 댓글이 되고 병합 전 리뷰의 판정으로도 읽힌다.
    // 부르는 쪽이 연 트랜잭션에서 부른다.
    fun record(claimed: ClaimedTask, response: String?, now: Instant): String? {
        val task: Task = claimed.task
        val projectId: ProjectId = task.projectId ?: return response
        // 목표를 나누는 작업의 응답은 이슈로 나눈 것 자체다(GoalPlanReader).
        if (task.kind == TaskKind.PLAN) return response
        val lines: List<String> = response?.lines() ?: return null
        val blocks: Map<IntRange, List<IssueDraft>> = try {
            AgentFinding.find(lines, jsonMapper).mapValues { (_, found) -> found.mapNotNull { filedIssueWriter.draft(it.title, it.body, it.evidence) } }.filterValues { it.isNotEmpty() }
        } catch (e: RuntimeException) {
            // 읽다가 잘못된 것 때문에 끝난 시도의 결과를 잃지 않는다. 적은 글은 응답에 그대로 남는다.
            log.error("작업 중에 발견한 문제를 읽지 못했다: task={}, attempt={}", task.id.value, claimed.attempt.id.value, e)
            return response
        }
        if (blocks.isEmpty()) return response
        val source = IssueSource.Work(task.id, claimed.attempt.id, task.issueNumber)
        val depth: Int = depthOf(task, projectId)
        val recorded: List<FiledIssue> = filedIssueRepository.findAll(task.id)
        // 적은 차례를 남긴다. DB는 백만분의 1초까지 적는다.
        val found: List<FiledIssue> = blocks.values.flatten().distinctBy { it.titleKey }.mapIndexed { index, draft -> FiledIssue.of(projectId, draft, source, depth, now.plusNanos(index * 1_000L)) }
            // 검증에 실패해 다시 한 시도는 앞의 시도가 적은 것을 또 적기 쉽다.
            .filter { issue -> recorded.none { it.draft.titleKey == issue.draft.titleKey } }
        val (repeated: List<FiledIssue>, fresh: List<FiledIssue>) = found.partition { issue -> recorded.any { issue.isSameAs(it) } }
        val accepted: List<FiledIssue> = fresh.take(countRemaining(recorded))
        // 저장할 수 없는 문제 하나 때문에 끝난 시도의 결과를 잃지 않는다.
        val lost: List<FiledIssue> = accepted.filterNot { filedIssueRepository.appendIfValid(it) }
        val left: List<FiledIssue> = fresh.drop(accepted.size)
        log.info("작업 중에 발견한 문제를 적었다: task={}, attempt={}, 등록할 것={}, 넘친 것={}, 앞의 것과 같은 곳={}", task.id.value, claimed.attempt.id.value, accepted.size - lost.size, left.size, repeated.size)
        val notes: List<String> = left.map { "- 작업 하나에서 등록할 수 있는 ${MAX_PER_TASK}개를 넘어 이슈로 등록하지 않은 문제: ${it.draft.title}" } +
            repeated.map { "- 앞에서 발견한 문제와 같은 곳이라 이슈로 등록하지 않은 문제: ${it.draft.title}" } +
            lost.map { "- 저장하지 못해 이슈로 등록하지 않은 문제: ${it.draft.title}" }
        return withoutBlocks(lines, blocks.keys, notes)
    }

    // 사람이 읽을 글에 정한 모양의 글을 남기지 않는다. 등록하지 못한 것(notes)은 제목이라도 남긴다. 리뷰의 판정은 마지막 두 줄에 있어야 하므로 그보다 앞에 적는다.
    private fun withoutBlocks(lines: List<String>, blocks: Set<IntRange>, notes: List<String>): String {
        val removed: Set<Int> = blocks.flatten().toSet()
        val verdict: Int = lines.indices.filter { it !in removed }.takeLastWhile { lines[it].isBlank() || MergeVerdict.isVerdictLine(lines[it]) }.firstOrNull { lines[it].isNotBlank() } ?: lines.size
        val notesAt: Int = minOf(removed.min(), verdict)
        val kept: MutableList<String> = mutableListOf()
        lines.forEachIndexed { index, line ->
            if (index == notesAt) kept += notes
            // 뺀 자리의 앞뒤에 있던 빈 줄은 하나만 남긴다.
            val isExtraBlank: Boolean = line.isBlank() && index - 1 in removed && kept.lastOrNull().isNullOrBlank()
            if (index !in removed && !isExtraBlank) kept += line
        }
        return kept.joinToString("\n").trim()
    }

    // 외부 PR을 올린 사람은 ADE에 일을 맡긴 것이 아니다. 외부인의 이슈는 사람이 그 이슈만 승인했다. 거기서 발견한 것도 사람이 정해야 시작한다.
    private fun depthOf(task: Task, projectId: ProjectId): Int {
        val parent: FiledIssue? = filedIssueRepository.findByNumber(projectId, task.issueNumber)
        return when {
            parent != null -> parent.depth + 1
            task.kind == TaskKind.REVIEW || task.goalId != null || goalRepository.findIssue(projectId, task.issueNumber) != null -> CREATED_DEPTH + 1
            issueAssignmentRepository.findByTask(task.id)?.approved != null -> CREATED_DEPTH + 1
            else -> 1
        }
    }

    companion object {
        // 이보다 많으면 사람이 다 보기 어렵고, 한 작업의 잘못된 판단이 이슈 목록을 채울 수 있다.
        const val MAX_PER_TASK = 3

        // 목표를 나눈 이슈는 ADE가 만든 첫 단계다.
        private const val CREATED_DEPTH = 1
    }
}
