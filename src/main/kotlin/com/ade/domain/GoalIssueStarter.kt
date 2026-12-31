package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ViewerRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 사람이 쓴 이슈에 "/ade 목표"라고 댓글을 쓰면 그 이슈를 Goal의 이슈로 삼아 시작한다.
// 지시는 지금의 이슈를 읽어 서버에 적어 둔 것이다. 사람이 읽지 않고 병합하는 일이라, 그 뒤에 고친 본문은 보지 않는다. 바꾸는 것은 GoalReviser로만 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalIssueStarter(
    private val issueReader: IssueReader,
    private val requestPolicy: RequestPolicy,
    private val viewerRepository: ViewerRepository,
    private val projectRepository: ProjectRepository,
    private val goalRepository: GoalRepository,
    private val inquiryRepository: InquiryRepository,
    private val goalStarter: GoalStarter,
    private val projectGate: ProjectGate,
    private val workOverlaps: WorkOverlaps,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val issueTracker: IssueTracker,
    private val unreadAnswers: UnreadAnswers,
    private val clock: Clock,
) {
    // 시작하지 못했으면 그 이유를 돌려준다. 그 이슈에 이미 맡긴 일이 있으면 WorkOverlapException, 그사이 다른 Goal이 시작했으면 GoalIssueException이다.
    // after는 Goal의 저장과 한 트랜잭션에서 한다. 이슈를 읽지 못했거나 그사이 프로젝트가 멈췄으면 예외가 나고, 부르는 쪽이 나중에 다시 한다.
    fun start(repository: TargetRepository, comment: PostedComment, after: (Goal) -> Unit): String? {
        val project: Project = checkNotNull(repository.projectId?.let { projectRepository.find(it) }) { "프로젝트가 없는 저장소입니다: ${repository.name}" }
        if (goalRepository.findIssue(project.id, comment.issueNumber) != null) return PART
        val viewer: Viewer = comment.remark.author.id?.let { viewerRepository.find(it) }?.takeIf { it.workspaceId == project.workspaceId } ?: return UNKNOWN_PERSON
        val issue: Issue = issueReader.find(repository.ref, comment.issueNumber) ?: return NOT_FOUND
        if (!requestPolicy.accepts(issue.author)) return NOT_OWN
        // 분류하며 물은 것에 답하고 바로 목표를 시작했다. 답을 읽은 뒤에 다시 한다.
        check(!unreadAnswers.isLeft(repository.ref, issue.number, issueTracker.findLabels(repository.ref, issue.number).orEmpty())) { "아직 읽지 않은 답이 있습니다: #${issue.number}" }
        // 물은 글이 길어 넘치면 답만 넣는다. 사람이 줄일 수 있는 글이 아니다.
        val instruction: String = instructionOf(repository.ref, issue, comment).takeIf { it.length <= TaskOrder.MAX_INSTRUCTION_LENGTH } ?: instructionOf(repository.ref, issue, comment, isBrief = true)
        if (instruction.isEmpty()) return EMPTY
        val excess: Int = instruction.length - TaskOrder.MAX_INSTRUCTION_LENGTH
        if (excess > 0) return "제목과 본문, 직접 작성한 댓글, 이 이슈의 질문에 답한 내용을 모두 합해 ${TaskOrder.MAX_INSTRUCTION_LENGTH}자까지 접수할 수 있습니다. ${excess}자를 줄인 뒤 `/ade 목표`라고 새로 작성해 주세요."
        goalStarter.start(viewer, project, repository, instruction, issueNumber = issue.number, before = { requireFree(repository.ref, issue.number) }, after = after)
        return null
    }

    // 접수를 차례로 하게 잠근 뒤에 본다. 확인한 뒤에 같은 이슈를 작업으로 맡는 일이 없다(TaskSubmitter).
    private fun requireFree(repository: RepositoryRef, issueNumber: Int) {
        projectGate.lockSubmissions(repository)
        if (!projectGate.lockReady(repository)) throw RepositoryNotAllowedException()
        if (goalRepository.isGoal(repository, issueNumber)) throw GoalIssueException()
        val open: List<WorkOverlap> = workOverlaps.findOpen(repository, issueNumber)
        if (open.isNotEmpty()) throw WorkOverlapException(open)
        inquiryWithdrawer.withdrawTriage(repository, issueNumber, Instant.now(clock))
    }

    // 첫 줄이 이슈의 제목이라 Goal의 이름이 된다. 제목은 Markdown이 아니라 주석처럼 생긴 것도 화면에 보인다. 뒤에서 주석으로 읽지 않게 끊어 둔다.
    // 서버에 시킨 말과 서버의 답은 지시가 아니다. 남이 쓴 댓글도 넣지 않는다. 앞의 댓글을 고쳐 시켰으면 고친 때까지 쓴 것을 넣는다.
    private fun instructionOf(repository: RepositoryRef, issue: Issue, comment: PostedComment, isBrief: Boolean = false): String {
        // 이슈를 분류하며 물어 받은 답. 댓글에는 "2"라고만 적혀 있을 수 있다.
        val decided: List<String> = inquiryRepository.findAll(repository, issue.number).filter { it.subject is InquirySubject.Triage }
            .mapNotNull { asked -> asked.answer?.text?.takeIf { it != TriageCommentWriter.RETRY }?.let { "${if (isBrief) "질문: ${asked.content.question}" else asked.content.describe()}\n답: $it" } }
        val earlier: List<String> = issue.comments.filter { requestPolicy.accepts(it.author) && !it.createdAt.isAfter(comment.updatedAt) && !Remark.isRequest(it.body) && Reply.MARK !in it.body }.map { it.body }
        val texts: List<String> = listOf(issue.body) + earlier.map { QuotedMail.remove(it) } + decided + comment.remark.goalAddition
        return (listOf(issue.title.withoutTagCharacters().replace("<!--", "<$ZERO_WIDTH_SPACE!--")) + texts.map { it.visibleText() })
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    companion object {
        private const val ZERO_WIDTH_SPACE = '\u200B'
        private const val PART = "ADE가 목표를 나누어 생성한 이슈이므로 별도의 목표로 시작할 수 없습니다. 수정할 내용이 있으면 이 이슈에 `/ade ` 뒤에 적어 작업으로 요청하거나, 목표 이슈에서 지시를 변경해 주세요."
        private const val UNKNOWN_PERSON = "목표를 요청한 사용자를 확인할 수 없습니다. ADE 화면에 한 번 로그인한 뒤 새로 작성해 주세요."
        private const val EMPTY = "이슈의 내용이 비어 있어 진행할 작업을 확인할 수 없습니다. 이슈 내용을 작성하고 `/ade 목표`라고 새로 작성해 주세요."
        private const val NOT_FOUND = "이슈를 찾지 못했습니다. 삭제됐거나 다른 저장소로 이동했는지 확인해 주세요."
        private const val NOT_OWN = "목표는 추가 확인 없이 병합까지 진행하므로 운영자가 직접 작성한 이슈만 접수합니다. 내용을 확인해 새 이슈로 작성한 뒤 그 이슈에 `/ade 목표`라고 작성해 주세요."
    }
}
