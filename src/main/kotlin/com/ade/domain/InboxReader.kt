package com.ade.domain

import com.ade.storage.InboxRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.ProjectWorkRepository
import org.springframework.stereotype.Component

// 사람을 기다리는 것을 모아 읽는다. workspaceId가 없으면(ade.mode=local) 모두다.
// 읽기만 하는 것에만 기댄다. ade inbox 명령(cli)이 서버 없이 이것을 쓴다.
@Component
class InboxReader(
    private val inboxRepository: InboxRepository,
    private val projectWorkRepository: ProjectWorkRepository,
    private val inquiryRepository: InquiryRepository,
    private val taskSummaryReader: TaskSummaryReader,
    private val autoMergeReader: AutoMergeReader,
) {
    fun count(workspaceId: WorkspaceId?): InboxCounts = countByProject(workspaceId).values.fold(InboxCounts.EMPTY) { all, counts -> all + counts }

    // 할 일도 끝나지 않은 작업도 없는 프로젝트는 나오지 않는다. 모두 더하면 count와 같다.
    fun countByProject(workspaceId: WorkspaceId?): Map<ProjectId?, InboxCounts> = inboxRepository.count(workspaceId)

    fun read(workspaceId: WorkspaceId?): Inbox = read(workspaceId, count(workspaceId), Inbox.PAGE_SIZE, others = 0)

    // 할 일은 묶음마다 size개까지, 사람의 차례가 아닌 작업은 others개까지 찾는다. 화면이 스스로 자주 다시 읽으므로 작업은 모두 찾은 뒤 한 번에 읽는다.
    fun read(workspaceId: WorkspaceId?, counts: InboxCounts, size: Int, others: Int): Inbox {
        fun find(turns: List<Turn>, limit: Int, newestFirst: Boolean = false): List<TaskId> =
            if (limit == 0 || turns.none { counts.turns.containsKey(it) }) emptyList() else inboxRepository.findTasks(workspaceId, turns, limit, newestFirst)
        val inquiries: List<Inquiry> = if (counts.questions == 0) emptyList() else inboxRepository.findInquiries(workspaceId, size).map { inquiryRepository.find(it) ?: throw InquiryNotFoundException() }
        val stopped: List<TaskId> = find(Turn.TASKS, size)
        val reviews: List<TaskId> = find(Turn.REVIEWS, size)
        val rest: List<TaskId> = find(Turn.entries.filter { it.isWorking }, others, newestFirst = true) + find(Turn.entries.filter { it.isWaiting }, others, newestFirst = true)
        val tasks: Map<TaskId, TaskSummary> = taskSummaryReader.readAll((inquiries.mapNotNull { it.asker } + stopped + reviews + rest).distinct(), autoMergeReader.findAll(reviews)).associateBy { it.task.id }
        return Inbox(
            counts = counts,
            questions = inquiries.map { inquiry -> InboxQuestion(inquiry, inquiry.asker?.let { tasks[it] }) },
            undecided = if (counts.undecided == 0) emptyList() else projectWorkRepository.findUndecided(workspaceId, size),
            projects = if (counts.projects == 0) emptyList() else inboxRepository.findStoppedProjects(workspaceId, size),
            tasks = stopped.map { tasks.getValue(it) },
            reviews = reviews.map { tasks.getValue(it) },
            others = rest.map { tasks.getValue(it) },
        )
    }

    private val Inquiry.asker: TaskId? get() = (subject as? InquirySubject.OfTask)?.taskId
}
