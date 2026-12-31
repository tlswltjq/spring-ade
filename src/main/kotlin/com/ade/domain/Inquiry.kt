package com.ade.domain

import java.time.Instant

// 일을 하다가 사람에게 물은 것. 답할 때까지 물은 일만 멈춘다. 분석의 질문(Question)은 제안과 함께 정하는 것이라 따로 둔다.
class Inquiry(
    val id: InquiryId,
    val subject: InquirySubject,
    // 물은 시도. 작업이 물었을 때만 있다.
    val attemptId: AttemptId?,
    val repository: RepositoryRef,
    // 질문을 달고 답을 받을 이슈나 PR의 번호. 없으면 화면에서만 답한다.
    val issueNumber: Int?,
    val content: InquiryContent,
    val status: InquiryStatus,
    // ANSWERED일 때만 있다. 한번 답하면 바꾸지 않는다.
    val answer: InquiryAnswer?,
    val askedAt: Instant,
    // 답할 수 있는 사람의 GitHub 이름. 있으면 GitHub에서는 이 사람의 답만 받는다. 밖에서 연 PR을 병합할지 물을 때만 있다.
    val decider: String? = null,
    // 답했거나 거둔 때. 열려 있으면 없다.
    val closedAt: Instant? = null,
    // 병합할지 물으며 함께 알린 것(OutsidePullRequestMerger). 답한 사람이 무엇을 알고 정했는지 본다.
    val told: Set<String> = emptySet(),
) {
    val isOpen: Boolean get() = status == InquiryStatus.OPEN

    // 받은 답을 부르는 이름. GitHub의 리뷰로 답한 사람은 질문의 번호를 보지 못했을 수 있다.
    val answerName: String get() = if (answer?.isReview == true) "${answer.by}의 리뷰" else "${id.label}의 답변"
    // 댓글을 쓰고 needs-human 라벨을 떼어 답하는 질문(NeedsHumanKeeper). 라벨은 ade.mode=app에서만 붙인다. PR을 병합할지는 라벨로 정하지 않는다.
    val isAnsweredByLabel: Boolean get() = repository.projectId != null && decider == null

    fun isOpenAt(time: Instant): Boolean = !askedAt.isAfter(time) && (closedAt == null || closedAt.isAfter(time))

    // GitHub의 이름은 대소문자를 가리지 않는다.
    fun mayBeAnsweredBy(login: String): Boolean = decider == null || decider.equals(login, ignoreCase = true)

    // 그렇게 답하면 남는 글. 없는 번호를 골랐으면 null이다.
    fun textOf(choice: InquiryChoice): String? = when (choice) {
        is InquiryChoice.Option -> content.options.getOrNull(choice.number - 1)?.let { AnswerText.join(it, choice.addition?.trim()) }
        is InquiryChoice.Text -> choice.text.trim()
    }
}

// 물을 것. 부르는 쪽이 만들어 InquiryDesk에 넘긴다.
class InquiryDraft(
    val subject: InquirySubject,
    val repository: RepositoryRef,
    val issueNumber: Int?,
    val content: InquiryContent,
    val attemptId: AttemptId? = null,
    val decider: String? = null,
    val told: Set<String> = emptySet(),
    // 답하는 법 가운데 가장 먼저 알릴 것. 댓글에만 적고 저장하지 않는다.
    val guide: String? = null,
    // 질문의 댓글에만 덧붙일 글. 화면에는 보여 주지 않는다.
    val note: String? = null,
    // 질문한 이슈의 등급. 모르면 null이다. 답변 없이 needs-human 라벨만 뗐을 때 할 일을 정한다(UnansweredRemoval).
    val grade: MergeGrade? = null,
)

// 답변 댓글 없이 needs-human 라벨만 뗐을 때 할 일. 질문의 댓글에 알린 대로 한다(PullRequestWriter.inquiryAsked, LabelAnswerer).
enum class UnansweredRemoval {
    // 설계를 바꾸지 않는 작은 수정(T1)이다. 추천한 선택지로 진행한다. 고친 것은 PR로 올라와 검사를 거친다.
    FOLLOW_RECOMMENDATION,

    // 라벨을 뗀 사람이 그 일을 맡겠다는 뜻으로 본다. 그 사람을 담당자로 지정하고 ADE는 질문과 작업을 취소한다(IssueHandover).
    HAND_OVER,

    // 목표의 질문은 담당자에게 넘길 일이 아니다. 답변을 받을 때까지 라벨을 다시 붙인다.
    ASK_AGAIN,
    ;

    companion object {
        fun of(draft: InquiryDraft): UnansweredRemoval = when {
            draft.subject is InquirySubject.Goal -> ASK_AGAIN
            draft.grade == MergeGrade.T1 && draft.content.recommended != null -> FOLLOW_RECOMMENDATION
            else -> HAND_OVER
        }
    }
}

// 글이 길면 table의 column에 맞춰 자른다. 모델이 쓴 글이라 길다고 버리지 않는다.
class InquiryContent private constructor(
    // 무엇을 정해야 하는지.
    val question: String,
    // 무엇을 보았고 왜 스스로 정하지 못했는지.
    val background: String?,
    // 비어 있으면 글로만 답한다.
    val options: List<String>,
    // 추천하는 선택지의 번호. 1부터 센다.
    val recommended: Int?,
    val reason: String?,
) {
    // 답과 함께 agent나 모델에 줄 글. "2번과 비슷하게 합니다"처럼 답해도 알 수 있게 선택지를 모두 적는다.
    fun describe(): String = listOfNotNull(
        "질문: $question", background, options.mapIndexed { index, option -> "${index + 1}. $option" }.ifEmpty { null }?.joinToString("\n", prefix = "선택지:\n"),
    ).joinToString("\n")

    companion object {
        const val MAX_OPTIONS = 4
        private const val MAX_QUESTION_LENGTH = 1000
        const val MAX_BACKGROUND_LENGTH = 4000
        private const val MAX_OPTION_LENGTH = 300
        private const val MAX_REASON_LENGTH = 1000

        // 저장된 것을 읽을 때도 쓴다. 다시 만들어도 같다.
        fun of(question: String, background: String? = null, options: List<String> = emptyList(), recommended: Int? = null, reason: String? = null): InquiryContent {
            val asked: String = checkNotNull(clean(question, MAX_QUESTION_LENGTH)) { "질문이 비어 있습니다." }
            val kept: List<String> = options.mapNotNull { clean(AnswerText.oneLine(it), MAX_OPTION_LENGTH) }
            check(kept.size == options.size && kept.size <= MAX_OPTIONS) { "선택지는 비어 있지 않은 글로 ${MAX_OPTIONS}개까지입니다." }
            return InquiryContent(asked, clean(background, MAX_BACKGROUND_LENGTH), kept, recommended?.takeIf { it in 1..kept.size }, clean(reason, MAX_REASON_LENGTH))
        }

        // 글자 하나(surrogate pair)의 가운데를 자르지 않는다.
        private fun clean(text: String?, limit: Int): String? = text?.trim()?.take(limit)?.dropLastWhile { it.isHighSurrogate() }?.trim()?.ifEmpty { null }
    }
}

class InquiryAnswer(
    // 선택지를 골랐으면 그 글이다. 덧붙인 말이 있으면 그 뒤에 있다(AnswerText).
    val text: String,
    // 고른 선택지의 번호. 글로 답했으면 없다.
    val option: Int?,
    // 답한 사람의 GitHub 이름. 로그인이 없는 서버의 화면에서 답했으면 없다.
    val by: String?,
    val answeredAt: Instant,
    // 답한 댓글이나 리뷰의 주소. 화면에서 답했으면 없다.
    val url: String? = null,
) {
    // 댓글이 아니라 GitHub의 리뷰로 답했다.
    val isReview: Boolean get() = url != null && PullRequestWriter.REVIEW in url

    companion object {
        const val MAX_LENGTH = 2000
    }
}

// 질문의 번호. 사람에게는 "Q12"로 보인다.
@JvmInline
value class InquiryId(val value: Long) {
    val label: String get() = "Q$value"
}

// 무엇이 물었는지.
sealed class InquirySubject {
    abstract val kind: InquirySubjectKind
    abstract val id: String

    data class OfTask(val taskId: TaskId) : InquirySubject() {
        override val kind: InquirySubjectKind get() = InquirySubjectKind.TASK
        override val id: String get() = taskId.value
    }

    // 지시 하나를 이슈로 나눠 끝까지 하는 것.
    data class Goal(override val id: String) : InquirySubject() {
        override val kind: InquirySubjectKind get() = InquirySubjectKind.GOAL
    }

    // 이슈의 분류. 답하면 답을 넣어 다시 분류한다.
    data class Triage(val triageId: TriageId) : InquirySubject() {
        override val kind: InquirySubjectKind get() = InquirySubjectKind.TRIAGE
        override val id: String get() = triageId.value
    }
}

enum class InquirySubjectKind {
    TASK,
    GOAL,
    TRIAGE,
}

enum class InquiryStatus {
    // 사람의 답을 기다린다.
    OPEN,
    ANSWERED,
    // 물은 일이 끝나거나 취소되어 답이 필요 없다.
    WITHDRAWN,
}

// 답. 선택지를 고르거나 글로 적는다.
sealed class InquiryChoice {
    // number는 1부터 센다. addition은 고른 것에 덧붙인 조건이다.
    class Option(val number: Int, val addition: String? = null) : InquiryChoice() {
        init {
            require(addition == null || addition.isNotBlank()) { "덧붙인 말이 비어 있습니다." }
        }
    }

    class Text(val text: String) : InquiryChoice() {
        init {
            require(text.isNotBlank() && text.length <= InquiryAnswer.MAX_LENGTH) { "답은 ${InquiryAnswer.MAX_LENGTH}자까지의 글이어야 합니다." }
        }
    }
}

class InquiryNotFoundException : RuntimeException()

class InquiryOptionNotFoundException : RuntimeException()

// 고른 선택지와 덧붙인 말을 합친 답이 InquiryAnswer.MAX_LENGTH를 넘는다.
class InquiryAnswerTooLongException : RuntimeException()

// 먼저 온 다른 답이 있다.
class InquiryAlreadyAnsweredException(val inquiry: Inquiry) : RuntimeException()

// 물은 일이 이미 끝났거나 취소됐다.
class InquiryWithdrawnException : RuntimeException()
