package com.ade.domain

import com.ade.storage.InboxRepository
import com.ade.storage.ProjectWorkRepository
import org.springframework.stereotype.Component

// 사람을 기다리는 것을 모아 읽는다. workspaceId가 없으면(ade.mode=local) 모두다.
@Component
class InboxReader(
    private val inboxRepository: InboxRepository,
    private val projectWorkRepository: ProjectWorkRepository,
    private val inquiryDesk: InquiryDesk,
    private val taskSummaryReader: TaskSummaryReader,
    private val autoMergeReader: AutoMergeReader,
) {
    fun count(workspaceId: WorkspaceId?): InboxCounts = inboxRepository.count(workspaceId)

    fun read(workspaceId: WorkspaceId?): Inbox = Inbox(
        counts = count(workspaceId),
        questions = readQuestions(workspaceId),
        undecided = projectWorkRepository.findUndecided(workspaceId, Inbox.PAGE_SIZE),
        projects = inboxRepository.findStoppedProjects(workspaceId, Inbox.PAGE_SIZE),
        tasks = taskSummaryReader.readAll(inboxRepository.findStoppedTasks(workspaceId, Inbox.PAGE_SIZE)),
        reviews = inboxRepository.findReviews(workspaceId, Inbox.PAGE_SIZE).let { taskSummaryReader.readAll(it, autoMergeReader.findAll(it)) },
    )

    private fun readQuestions(workspaceId: WorkspaceId?): List<InboxQuestion> {
        val inquiries: List<Inquiry> = inboxRepository.findInquiries(workspaceId, Inbox.PAGE_SIZE).map { inquiryDesk.read(it) }
        val askers: List<TaskId> = inquiries.mapNotNull { (it.subject as? InquirySubject.OfTask)?.taskId }.distinct()
        val tasks: Map<TaskId, TaskSummary> = taskSummaryReader.readAll(askers).associateBy { it.task.id }
        return inquiries.map { inquiry -> InboxQuestion(inquiry, (inquiry.subject as? InquirySubject.OfTask)?.let { tasks[it.taskId] }) }
    }
}
