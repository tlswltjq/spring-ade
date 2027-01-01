package com.ade

import com.ade.domain.ClosedIssue
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueLabel
import com.ade.domain.IssueText
import com.ade.domain.IssueTracker
import com.ade.domain.LabelChange
import com.ade.domain.Labeler
import com.ade.domain.OpenIssue
import com.ade.domain.RepositoryRef
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

// GitHub의 이슈와 라벨을 메모리에 둔다. 저장소는 구분하지 않는다.
class FakeIssueTracker : IssueTracker {
    // 열린 이슈. 이슈 번호마다 하나다.
    val open: MutableMap<Int, OpenIssue> = ConcurrentHashMap()

    val closed: MutableList<ClosedIssue> = CopyOnWriteArrayList()

    // 닫힌 이슈를 등록한 사람.
    val closedAuthors: MutableMap<Int, IssueAuthor> = ConcurrentHashMap()

    @Volatile
    var readme: String? = null

    @Volatile
    var intent: String? = null

    // 지금 붙어 있는 라벨을 마지막으로 붙인 사람.
    val labelers: MutableMap<Pair<Int, IssueLabel>, Labeler> = ConcurrentHashMap()

    // 열린 PR의 번호와 붙어 있는 라벨.
    val pullRequests: MutableMap<Int, Set<IssueLabel>> = ConcurrentHashMap()

    // 라벨을 마지막으로 붙이거나 뗀 기록.
    val changes: MutableMap<Pair<Int, IssueLabel>, LabelChange> = ConcurrentHashMap()

    // 라벨을 뗀 기록.
    val removals: MutableSet<Pair<Int, IssueLabel>> = ConcurrentHashMap.newKeySet()

    // 저장소에 쓸 수 있는 사람의 GitHub 이름.
    val writers: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 담당자로 지정한 PR의 번호와 담당자. 이슈의 담당자는 open에 있다.
    val assigned: MutableMap<Int, List<String>> = ConcurrentHashMap()

    // 저장소에 쓸 수 있어도 담당자로 지정되지 않는 사람.
    val unassignable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 이슈마다 먼저 끝나야 하는 열린 이슈의 번호.
    val blockers: MutableMap<Int, List<Int>> = ConcurrentHashMap()

    // 이슈의 제목과 본문. 정하지 않으면 등록한 뒤에 고치지 않은 것이다.
    val texts: MutableMap<Int, IssueText> = ConcurrentHashMap()

    // 호출한 순서대로 남긴 기록. 예: "addLabels octo/sample 3 [bug, tier:T1]"
    val calls: MutableList<String> = CopyOnWriteArrayList()

    // 값이 있으면 모든 호출이 이 예외로 실패한다.
    @Volatile
    var failure: RuntimeException? = null

    // 이 저장소("owner/name")의 호출만 실패한다.
    val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 이 이슈를 묻는 호출만 실패한다.
    val brokenIssues: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun clear() {
        open.clear()
        closed.clear()
        closedAuthors.clear()
        labelers.clear()
        pullRequests.clear()
        changes.clear()
        removals.clear()
        writers.clear()
        assigned.clear()
        unassignable.clear()
        blockers.clear()
        texts.clear()
        calls.clear()
        readme = null
        intent = null
        failure = null
        broken.clear()
        brokenIssues.clear()
    }

    fun add(issue: OpenIssue) {
        open[issue.number] = issue
    }

    // 사람이 GitHub에서 직접 라벨을 붙인 것처럼 만든다.
    fun label(number: Int, label: IssueLabel, by: String, at: Instant = LABELED_AT) = attach(number, label, Labeler(by, isServer = false, at))

    // 사람이 GitHub에서 직접 라벨을 뗀 것처럼 만든다.
    fun unlabel(number: Int, label: IssueLabel, by: String, userId: Long? = null, isBot: Boolean = false, at: Instant = Instant.now()) =
        detach(number, label, LabelChange(isAttached = false, by, userId, isServer = false, isBot, at))

    override fun findOpen(repository: RepositoryRef): List<OpenIssue> {
        record("findOpen ${repository.name}")
        return newest().take(IssueTracker.MAX_ISSUES)
    }

    override fun findOpenSince(repository: RepositoryRef, since: Instant): List<OpenIssue> {
        record("findOpen ${repository.name}")
        return newest().filterIndexed { index, issue -> index < IssueTracker.MAX_ISSUES || !issue.createdAt.isBefore(since) }
    }

    private fun newest(): List<OpenIssue> = open.values.sortedWith(compareByDescending<OpenIssue> { it.createdAt }.thenByDescending { it.number })

    override fun findOpen(repository: RepositoryRef, label: IssueLabel): List<OpenIssue> {
        record("findOpen ${repository.name} ${label.text}")
        return open.values.filter { it.has(label) }.sortedWith(compareBy({ it.createdAt }, { it.number }))
    }

    override fun find(repository: RepositoryRef, number: Int): OpenIssue? {
        record("find ${repository.name} $number")
        return open[number]
    }

    override fun findAuthor(repository: RepositoryRef, number: Int): IssueAuthor? {
        record("findAuthor ${repository.name} $number")
        return open[number]?.author ?: closedAuthors[number]
    }

    override fun findReadme(repository: RepositoryRef): String? {
        record("findReadme ${repository.name}")
        return readme
    }

    override fun findIntent(repository: RepositoryRef): String? {
        record("findIntent ${repository.name}")
        return intent
    }

    override fun findRecentlyClosed(repository: RepositoryRef): List<ClosedIssue> {
        record("findRecentlyClosed ${repository.name}")
        return closed.take(30)
    }

    override fun addLabels(repository: RepositoryRef, number: Int, labels: Set<IssueLabel>) {
        record("addLabels ${repository.name} $number ${labels.map { it.text }}")
        labels.forEach { attach(number, it, Labeler(SERVER, isServer = true, Instant.now())) }
    }

    override fun removeLabel(repository: RepositoryRef, number: Int, label: IssueLabel) {
        record("removeLabel ${repository.name} $number ${label.text}")
        detach(number, label, LabelChange(isAttached = false, SERVER, userId = null, isServer = true, isBot = true, Instant.now()))
    }

    override fun findLabels(repository: RepositoryRef, number: Int): Set<String>? {
        record("findLabels ${repository.name} $number")
        return open[number]?.labels ?: pullRequests[number]?.map { it.text }?.toSet()
    }

    override fun findLabeled(repository: RepositoryRef, label: IssueLabel): Set<Int> {
        record("findLabeled ${repository.name} ${label.text}")
        return open.values.filter { it.has(label) }.map { it.number }.toSet() + pullRequests.filterValues { label in it }.keys
    }

    override fun findLabelChange(repository: RepositoryRef, number: Int, label: IssueLabel): LabelChange? {
        record("findLabelChange ${repository.name} $number ${label.text}")
        return changes[number to label]
    }

    override fun findLabeler(repository: RepositoryRef, number: Int, label: IssueLabel): Labeler? {
        record("findLabeler ${repository.name} $number ${label.text}")
        return labelers[number to label]
    }

    override fun wasRemoved(repository: RepositoryRef, number: Int, label: IssueLabel): Boolean {
        record("wasRemoved ${repository.name} $number ${label.text}")
        return number to label in removals
    }

    override fun canWrite(repository: RepositoryRef, login: String): Boolean {
        record("canWrite ${repository.name} $login")
        return login in writers
    }

    // GitHub처럼 저장소에 쓸 수 없는 계정은 담당자가 되지 못한다.
    override fun assign(repository: RepositoryRef, number: Int, login: String): Boolean {
        record("assign ${repository.name} $number $login")
        if (login !in writers || login in unassignable) return false
        val issue: OpenIssue? = open[number]
        if (issue == null && number !in pullRequests) return false
        if (issue != null) open[number] = with(issue) { OpenIssue(number, title, author, labels, (assignees + login).distinct(), createdAt, appId, updatedAt = updatedAt.plusSeconds(1)) }
        else assigned[number] = (assigned[number].orEmpty() + login).distinct()
        return true
    }

    override fun findText(repository: RepositoryRef, number: Int): IssueText? {
        record("findText ${repository.name} $number")
        return texts[number] ?: open[number]?.let { IssueText(it.title, BODY, editedAt = null) }
    }

    override fun findOpenBlockers(repository: RepositoryRef, number: Int): List<Int> {
        record("findOpenBlockers ${repository.name} $number")
        return blockers[number].orEmpty()
    }

    private fun record(call: String) {
        calls += call
        failure?.let { throw it }
        val words: List<String> = call.split(' ')
        if (words[1] in broken || words.getOrNull(2)?.toIntOrNull()?.let { it in brokenIssues } == true) throw GitHubUnavailableException("끊김")
    }

    // GitHub처럼 이미 붙은 라벨을 다시 붙이면 붙인 사람이 바뀌지 않는다.
    private fun attach(number: Int, label: IssueLabel, labeler: Labeler) {
        val issue: OpenIssue? = open[number]
        val attached: Set<IssueLabel>? = pullRequests[number]
        if (if (issue != null) issue.has(label) else attached == null || label in attached) return
        if (issue != null) open[number] = issue.withLabels(issue.labels + label.text) else pullRequests[number] = attached.orEmpty() + label
        labelers[number to label] = labeler
        changes[number to label] = LabelChange(isAttached = true, labeler.login, userId = null, labeler.isServer, isBot = labeler.isServer, labeler.at)
    }

    private fun detach(number: Int, label: IssueLabel, change: LabelChange) {
        val issue: OpenIssue? = open[number]
        val attached: Set<IssueLabel>? = pullRequests[number]
        if (if (issue != null) !issue.has(label) else attached == null || label !in attached) return
        if (issue != null) open[number] = issue.withLabels(issue.labels.filterNot { label.matches(it) }.toSet()) else pullRequests[number] = attached.orEmpty() - label
        labelers -= number to label
        removals += number to label
        changes[number to label] = change
    }

    private fun OpenIssue.withLabels(labels: Set<String>) = OpenIssue(number, title, author, labels, assignees, createdAt, appId, updatedAt = updatedAt.plusSeconds(1))

    companion object {
        const val SERVER = "ade[bot]"
        const val BODY = "이슈의 본문"
        val LABELED_AT: Instant = Instant.parse("2026-01-02T03:04:05Z")
    }
}
