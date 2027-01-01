package com.ade.domain

import java.time.Instant

// 이슈를 접수하고 할당하는 데 필요한 것을 읽고, 라벨을 붙이고 뗀다. 구현은 storage에 둔다(HttpIssueTracker).
// GitHub에 연결하지 못하면 GitHubUnavailableException, 권한이나 저장소의 설정을 고쳐야 하면 IllegalStateException이다.
interface IssueTracker {
    // 열린 이슈. 최근에 등록한 것부터 PR을 포함해 MAX_ISSUES개까지 읽고 PR은 제외한다. 참고 목록에 쓴다.
    fun findOpen(repository: RepositoryRef): List<OpenIssue>

    // 열린 이슈. findOpen의 범위에 더해, since 이후에 등록한 것은 개수와 상관없이 모두 읽는다. 최근에 등록한 것부터다. PR은 제외한다.
    fun findOpenSince(repository: RepositoryRef, since: Instant): List<OpenIssue>

    // 그 라벨이 붙은 열린 이슈 전부. 먼저 등록한 것부터다. PR은 제외한다. 한 쪽이라도 읽지 못하면 일부만 돌려주지 않고 예외다.
    fun findOpen(repository: RepositoryRef, label: IssueLabel): List<OpenIssue>

    // 닫혔거나 없거나 PR이면 null이다. 저장소를 볼 수 없으면 예외다.
    fun find(repository: RepositoryRef, number: Int): OpenIssue?

    // 이슈를 등록한 사람. 닫힌 이슈도 읽는다. 이슈가 없거나 PR이면 null이다.
    fun findAuthor(repository: RepositoryRef, number: Int): IssueAuthor?

    // 최근에 닫힌 이슈. 최대 30개다. PR은 제외한다. 중복이거나 이미 끝난 요청인지 판단하는 데만 쓴다.
    fun findRecentlyClosed(repository: RepositoryRef): List<ClosedIssue>

    // 기본 브랜치의 README. 없으면 null이다.
    fun findReadme(repository: RepositoryRef): String?

    // 기본 브랜치의 INTENT.md. 프로젝트의 의도를 적은 문서다. 없거나 비어 있으면 null이다. 저장소를 볼 수 없으면 예외다.
    fun findIntent(repository: RepositoryRef): String?

    // 이미 붙은 라벨은 그대로 둔다. 저장소에 없는 라벨은 설명과 색을 정해 먼저 만든다. 이슈가 없어졌으면 아무것도 하지 않는다.
    fun addLabels(repository: RepositoryRef, number: Int, labels: Set<IssueLabel>)

    // 붙어 있지 않거나 이슈가 없어졌으면 아무것도 하지 않는다.
    fun removeLabel(repository: RepositoryRef, number: Int, label: IssueLabel)

    // 열린 이슈나 PR에 지금 붙어 있는 라벨의 이름. 닫혔거나 없어졌으면 null이다.
    fun findLabels(repository: RepositoryRef, number: Int): Set<String>?

    // 그 라벨이 붙어 있는 열린 이슈와 PR의 번호. 방금 바뀐 것은 아직 없을 수 있다.
    fun findLabeled(repository: RepositoryRef, label: IssueLabel): Set<Int>

    // 그 라벨을 마지막으로 붙이거나 뗀 기록. PR도 된다. 이슈가 없거나 기록을 찾지 못하면 null이다.
    fun findLabelChange(repository: RepositoryRef, number: Int, label: IssueLabel): LabelChange?

    // 그 라벨을 마지막으로 붙인 사람. 지워진 계정이면 이름이 ghost다. 지금 붙어 있지 않거나 기록을 찾지 못하면 null이다.
    fun findLabeler(repository: RepositoryRef, number: Int, label: IssueLabel): Labeler?

    // 그 라벨을 뗀 적이 있는지. 사람이 뗀 라벨을 다시 붙이지 않는 데 쓴다.
    fun wasRemoved(repository: RepositoryRef, number: Int, label: IssueLabel): Boolean

    // 저장소에 쓸 수 있는 사람인지(GitHub의 write, maintain, admin). 공개 저장소에는 누구나 read 권한이 있다.
    fun canWrite(repository: RepositoryRef, login: String): Boolean

    // 이슈나 PR의 담당자로 지정한다. 이미 있는 담당자는 그대로 둔다. 지정됐으면 true다. 담당자가 될 수 없는 계정이거나, 담당자를 더 지정할 수 없거나, 이슈가 없어졌으면 false다.
    fun assign(repository: RepositoryRef, number: Int, login: String): Boolean

    // 이 이슈보다 먼저 끝나야 하는 이슈(GitHub의 blocked by) 가운데 아직 열려 있는 것의 번호.
    fun findOpenBlockers(repository: RepositoryRef, number: Int): List<Int>

    // 이슈의 지금 제목과 본문, 그리고 마지막으로 고친 때. 이슈가 없어졌으면 null이다.
    fun findText(repository: RepositoryRef, number: Int): IssueText?

    companion object {
        const val MAX_ISSUES = 500
    }
}

class OpenIssue(
    val number: Int,
    val title: String,
    val author: IssueAuthor,
    // 라벨의 이름. ADE가 쓰지 않는 라벨도 들어 있다.
    val labels: Set<String>,
    // 담당자의 GitHub 이름.
    val assignees: List<String>,
    val createdAt: Instant,
    // 등록한 사람이 GitHub App이면 그 App의 id. 사람이면 null이다.
    val appId: Long? = null,
    // 댓글이나 라벨을 포함해 이슈에 마지막으로 변화가 있었던 때.
    val updatedAt: Instant = createdAt,
) {
    // ADE가 맡을 이슈. 담당자가 있으면 `ade` 라벨이 있어도 사람이 처리한다.
    val isForAde: Boolean get() = has(IssueLabel.ADE) && assignees.isEmpty()

    // 라벨에 적힌 등급. 여러 개 붙어 있으면 가장 높은 것이다.
    val grade: MergeGrade? get() = IssueLabel.GRADES.filterValues { has(it) }.keys.maxOrNull()

    fun has(label: IssueLabel): Boolean = labels.any { label.matches(it) }
}

class IssueText(
    val title: String,
    // Markdown이 아니라 GitHub가 화면에 보이는 글만 뽑은 것이다. 주석처럼 보이지 않는 글과 링크의 주소가 없고, 표나 목록의 모양도 없다.
    val body: String,
    // 제목이나 본문을 마지막으로 고친 때. 등록한 뒤에 고치지 않았으면 null이다.
    val editedAt: Instant?,
)

class ClosedIssue(
    val number: Int,
    val title: String,
    // 완료가 아니라 하지 않기로 하고 닫았다(not planned, duplicate).
    val isDropped: Boolean,
)

class Labeler(
    val login: String,
    // ADE의 GitHub App이 붙였다.
    val isServer: Boolean,
    val at: Instant,
)

// 라벨을 붙이거나 뗀 기록 하나.
class LabelChange(
    // 붙였으면 true, 뗐으면 false다.
    val isAttached: Boolean,
    // 지워진 계정이면 "ghost"다.
    val login: String,
    // GitHub의 숫자 id. 지워진 계정이면 없다.
    val userId: Long?,
    // ADE의 GitHub App이 했다.
    val isServer: Boolean,
    // App이나 workflow가 했다. ADE도 든다.
    val isBot: Boolean,
    // GitHub의 시각이다. 초 단위다.
    val at: Instant,
)

// ADE가 이슈에 붙이는 라벨 전부. 이 밖의 라벨은 붙이거나 떼지 않는다.
enum class IssueLabel(
    // GitHub는 라벨의 대소문자를 구분하지 않는다.
    val text: String,
    val description: String,
    // GitHub 라벨의 색. "#"은 적지 않는다.
    val color: String,
) {
    BUG("bug", "의도와 다르게 동작하는 문제", "d73a4a"),
    ENHANCEMENT("enhancement", "새 기능이나 개선", "a2eeef"),
    DOCUMENTATION("documentation", "문서 작업", "0075ca"),
    QUESTION("question", "질문이나 문의", "d876e3"),
    T1("tier:T1", "설계 변경 없는 수정", "c2e0c6"),
    T2("tier:T2", "소규모 기능 추가", "bfd4f2"),
    T3("tier:T3", "기존 사용 방식 변경", "fef2c0"),
    T4("tier:T4", "새로운 개념 도입", "f9d0c4"),
    ADE("ade", "ADE가 맡아 처리하는 이슈", "5319e7"),
    NEEDS_HUMAN("needs-human", "사람의 답변이나 결정을 기다리는 이슈와 PR", "fbca04"),
    ;

    fun matches(name: String): Boolean = name.equals(text, ignoreCase = true)

    companion object {
        val KINDS: Set<IssueLabel> = setOf(BUG, ENHANCEMENT, DOCUMENTATION, QUESTION)
        val GRADES: Map<MergeGrade, IssueLabel> = mapOf(MergeGrade.T1 to T1, MergeGrade.T2 to T2, MergeGrade.T3 to T3, MergeGrade.T4 to T4)
    }
}
