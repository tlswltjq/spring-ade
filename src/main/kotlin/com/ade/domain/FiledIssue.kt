package com.ade.domain

import java.text.Normalizer
import java.time.Instant
import java.util.UUID

// ADE가 GitHub에 등록하는 이슈. 사람이 화면에서 적었거나(SCREEN), 에이전트가 작업과 리뷰 중에 발견한 것이다(WORK). 목표를 나눈 이슈는 GoalIssue다.
data class FiledIssue(
    // "fil_" + 16진수 32자.
    val id: String,
    val projectId: ProjectId,
    val draft: IssueDraft,
    val source: IssueSource,
    // 사람이 등록한 이슈에서 몇 단계 떨어졌는지. 화면에서 등록했으면 0, 사람이 쓴 이슈의 작업에서 발견했으면 1, ADE가 만든 이슈의 작업에서 발견했으면 2 이상이다.
    val depth: Int,
    val issue: IssuePublication,
    val status: FiledIssueStatus,
    // DUPLICATE면 이미 있던 이슈의 번호.
    val duplicateOf: Int?,
    // 마지막으로 등록하지 못한 이유. 등록했으면 없다. DUPLICATE면 등록을 기다리다 뒤늦게 안 것에만 있다. 적은 사람에게 아직 알리지 않은 것이다.
    val reason: String?,
    val createdAt: Instant,
    // PENDING이 아니게 된 때.
    val settledAt: Instant?,
) {
    val origin: IssueOrigin get() = if (source is IssueSource.Screen) IssueOrigin.SCREEN else IssueOrigin.WORK

    // 사람이 `ade` 라벨을 붙이지 않아도 작업을 시작해도 되는지. ADE가 만든 이슈의 작업에서 또 발견한 것까지 시작하면 끝없이 이어질 수 있다.
    val mayStartAlone: Boolean get() = depth <= MAX_ALONE_DEPTH

    // 이 문제를 다루는 이슈의 번호. 등록했으면 그 이슈, 같은 이슈가 있어 등록하지 않았으면 그것이다.
    val number: Int? get() = issue.number ?: duplicateOf

    // 한 작업에서 같은 문제를 다시 적은 것인지. 제목이 같거나, 다른 시도가 같은 줄을 근거로 들었으면 그렇다. 제목이 비슷한 것만으로는 다른 문제일 수 있어 같다고 보지 않는다.
    fun isSameAs(earlier: FiledIssue): Boolean {
        if (draft.titleKey == earlier.draft.titleKey) return true
        val isSameAttempt: Boolean = (source as? IssueSource.Work)?.attemptId == (earlier.source as? IssueSource.Work)?.attemptId
        return !isSameAttempt && draft.location != null && draft.location == earlier.draft.location
    }

    fun filedAs(number: Int, now: Instant): FiledIssue = copy(issue = issue.copy(number = number), status = FiledIssueStatus.FILED, reason = null, settledAt = now)

    fun duplicateOf(number: Int, now: Instant, reason: String? = null): FiledIssue = copy(status = FiledIssueStatus.DUPLICATE, duplicateOf = number, reason = reason, settledAt = now)

    // GitHub가 거절했다. 화면에서 등록한 것은 사람이 바로 고쳐 다시 등록할 수 있어 되풀이하지 않는다.
    fun refusedFor(reason: String, now: Instant): FiledIssue {
        val refused: IssuePublication = issue.copy(requestedAt = null, refusals = issue.refusals + 1)
        val isOver: Boolean = origin == IssueOrigin.SCREEN || refused.isRefused
        return copy(issue = refused, reason = reason, status = if (isOver) FiledIssueStatus.REFUSED else status, settledAt = if (isOver) now else null)
    }

    companion object {
        fun of(projectId: ProjectId, draft: IssueDraft, source: IssueSource, depth: Int, now: Instant) =
            FiledIssue("fil_" + UUID.randomUUID().toString().replace("-", ""), projectId, draft, source, depth, IssuePublication.NONE, FiledIssueStatus.PENDING, duplicateOf = null, reason = null, createdAt = now, settledAt = null)

        private const val MAX_ALONE_DEPTH = 1
    }
}

enum class IssueOrigin { SCREEN, WORK }

// 이슈를 등록한 곳.
sealed interface IssueSource {
    // 사람이 프로젝트의 화면에서 적었다. login은 그때의 GitHub 이름이다.
    data class Screen(val by: UserId, val login: String) : IssueSource

    // 에이전트가 이 시도에서 발견했다. number는 그 작업의 이슈다. 외부 PR을 리뷰하는 작업이면 그 PR이다.
    data class Work(val taskId: TaskId, val attemptId: AttemptId, val number: Int) : IssueSource
}

enum class FiledIssueStatus {
    // 아직 등록하지 않았거나, 등록됐는지 모른다. 서버가 이어서 한다(IssueFiler).
    PENDING,
    FILED,

    // 같은 이슈가 이미 있어 등록하지 않았다.
    DUPLICATE,

    // GitHub가 거절해 그만뒀다.
    REFUSED,
}

// 등록할 글. 보이지 않는 글자와 비밀 값을 뺀 것이다(FiledIssueWriter.draft).
data class IssueDraft(
    val title: String,
    val body: String,
    // 근거로 든 "경로:줄 설명". 화면에서 적었으면 비어 있다.
    val evidence: List<String> = emptyList(),
) {
    val titleKey: String get() = keyOf(title)

    // 첫 근거의 "경로:줄". 줄을 적지 않았으면 없다.
    val location: String? get() = evidence.firstOrNull()?.let { LOCATION.find(it)?.groupValues?.get(1) }

    // agent에게 넘길 글. GitHub의 본문은 저장소의 다른 구성원이 고쳤을 수 있어 쓰지 않는다.
    val text: String get() = if (evidence.isEmpty()) body else "$body\n\n## 근거\n\n${evidence.joinToString("\n") { "- $it" }}"

    companion object {
        const val MAX_TITLE_LENGTH = 200
        const val MAX_BODY_LENGTH = 20_000
        const val MAX_EVIDENCE = 10

        private val LOCATION = Regex("""^`?([^\s`:]+:\d{1,9})""")

        private val PUNCTUATION = Regex("""[\s`'"“”‘’.,:;!?()\[\]。…]+""")
        private val THOUSANDS = Regex("""(?<=\d),(?=\d{3}(?!\d))""")
        private val INDEX = Regex("""\d{1,9}]""")

        // 띄어쓰기, 대소문자, 문장 부호만 다른 제목은 같은 제목으로 본다. 글자가 하나라도 다르면(예: 주문 API와 결제 API) 다른 제목이다.
        fun keyOf(title: String): String {
            val normalized: String = Normalizer.normalize(title.withoutInvisibleCharacters(), Normalizer.Form.NFKC).lowercase()
            val text: String = normalized.replace(THOUSANDS, "")
            return text.replace(PUNCTUATION) { meaningOf(it.value, text, it.range.first, it.range.last + 1) }.ifEmpty { normalized.trim() }.take(MAX_TITLE_LENGTH).dropLastWhile { it.isHighSurrogate() }
        }

        // 빈칸과 문장 부호 가운데 뜻이 있는 것만 남긴다. 숫자 사이에 있는 것(1.5초와 15초), 차례를 적은 것(a[0]), 반대를 뜻하는 것(!isActive)이다.
        private fun meaningOf(punctuation: String, text: String, start: Int, end: Int): String {
            val next: Char = text.getOrNull(end) ?: return ""
            return when {
                next.isDigit() && text.getOrNull(start - 1)?.isDigit() == true -> if (punctuation in setOf(".", ":", ",")) punctuation else " "
                punctuation.endsWith("[") && INDEX.matchesAt(text, end) -> "["
                punctuation.endsWith("!") && (next in 'a'..'z' || next == '=') -> "!"
                else -> ""
            }
        }
    }
}

// 비었거나 너무 긴 이슈.
class InvalidIssueDraftException : RuntimeException()

// 화면에서 등록한 이슈. created가 false면 같은 key로 이미 등록한 것이다.
class IssueFiling(
    val issue: FiledIssue,
    val created: Boolean,
)
