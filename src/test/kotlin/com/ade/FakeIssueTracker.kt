package com.ade

import com.ade.domain.ClosedIssue
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTracker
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

    @Volatile
    var readme: String? = null

    // 지금 붙어 있는 라벨을 마지막으로 붙인 사람.
    val labelers: MutableMap<Pair<Int, IssueLabel>, Labeler> = ConcurrentHashMap()

    // 저장소에 쓸 수 있는 사람의 GitHub 이름.
    val writers: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 이슈마다 먼저 끝나야 하는 열린 이슈의 번호.
    val blockers: MutableMap<Int, List<Int>> = ConcurrentHashMap()

    // 호출한 순서대로 남긴 기록. 예: "addLabels octo/sample 3 [bug, tier:T1]"
    val calls: MutableList<String> = CopyOnWriteArrayList()

    // 값이 있으면 모든 호출이 이 예외로 실패한다.
    @Volatile
    var failure: RuntimeException? = null

    fun clear() {
        open.clear()
        closed.clear()
        labelers.clear()
        writers.clear()
        blockers.clear()
        calls.clear()
        readme = null
        failure = null
    }

    fun add(issue: OpenIssue) {
        open[issue.number] = issue
    }

    // 사람이 GitHub에서 직접 라벨을 붙인 것처럼 만든다.
    fun label(number: Int, label: IssueLabel, by: String, at: Instant = LABELED_AT) = attach(number, label, Labeler(by, isServer = false, at))

    override fun findOpen(repository: RepositoryRef): List<OpenIssue> {
        record("findOpen ${repository.name}")
        return open.values.sortedWith(compareByDescending<OpenIssue> { it.createdAt }.thenByDescending { it.number }).take(IssueTracker.MAX_ISSUES)
    }

    override fun find(repository: RepositoryRef, number: Int): OpenIssue? {
        record("find ${repository.name} $number")
        return open[number]
    }

    override fun findReadme(repository: RepositoryRef): String? {
        record("findReadme ${repository.name}")
        return readme
    }

    override fun findRecentlyClosed(repository: RepositoryRef): List<ClosedIssue> {
        record("findRecentlyClosed ${repository.name}")
        return closed.take(30)
    }

    override fun addLabels(repository: RepositoryRef, number: Int, labels: Set<IssueLabel>) {
        record("addLabels ${repository.name} $number ${labels.map { it.text }}")
        labels.forEach { attach(number, it, Labeler(SERVER, isServer = true, LABELED_AT)) }
    }

    override fun removeLabel(repository: RepositoryRef, number: Int, label: IssueLabel) {
        record("removeLabel ${repository.name} $number ${label.text}")
        val issue: OpenIssue = open[number] ?: return
        open[number] = issue.withLabels(issue.labels.filterNot { label.matches(it) }.toSet())
        labelers -= number to label
    }

    override fun findLabeler(repository: RepositoryRef, number: Int, label: IssueLabel): Labeler? {
        record("findLabeler ${repository.name} $number ${label.text}")
        return labelers[number to label]
    }

    override fun canWrite(repository: RepositoryRef, login: String): Boolean {
        record("canWrite ${repository.name} $login")
        return login in writers
    }

    override fun findOpenBlockers(repository: RepositoryRef, number: Int): List<Int> {
        record("findOpenBlockers ${repository.name} $number")
        return blockers[number].orEmpty()
    }

    private fun record(call: String) {
        calls += call
        failure?.let { throw it }
    }

    // GitHub처럼 이미 붙은 라벨을 다시 붙이면 붙인 사람이 바뀌지 않는다.
    private fun attach(number: Int, label: IssueLabel, labeler: Labeler) {
        val issue: OpenIssue = open[number] ?: return
        if (issue.has(label)) return
        open[number] = issue.withLabels(issue.labels + label.text)
        labelers[number to label] = labeler
    }

    private fun OpenIssue.withLabels(labels: Set<String>) = OpenIssue(number, title, author, labels, assignees, createdAt, appId)

    companion object {
        const val SERVER = "ade[bot]"
        val LABELED_AT: Instant = Instant.parse("2026-01-02T03:04:05Z")
    }
}
