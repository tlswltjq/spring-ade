package com.ade.domain

import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueTitleRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 적어 둔 이슈의 제목을 읽고 적는다. 제목은 누구나 지을 수 있는 글이다. 보여 주는 데와 PR의 제목에만 쓰고 agent의 prompt에 넣지 않는다.
@Component
class IssueTitles(
    private val issueTitleRepository: IssueTitleRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val clock: Clock,
) {
    fun find(task: Task): String? = findAll(listOf(task))[task.id]

    // 아직 모르는 것은 나오지 않는다. `ade` 라벨로 승인받은 제목이 있으면 그것이다. 승인한 뒤에 바꾼 제목이 commit과 PR에 들어가지 않게 한다.
    fun findAll(tasks: Collection<Task>): Map<TaskId, String> {
        val approved: Map<TaskId, String> = issueAssignmentRepository.findApprovedTitles(tasks.map { it.id })
        return approved.mapValues { shorten(it.value) }.filterValues { it.isNotEmpty() } + tasks.filter { it.id !in approved }.groupBy { it.repository.key }.values.flatMap { group ->
            val titles: Map<Int, String> = issueTitleRepository.findAll(group.first().repository, group.map { it.issueNumber }.toSet())
            group.mapNotNull { task -> titles[task.issueNumber]?.let { task.id to it } }
        }
    }

    // 작업을 맡기지 않은 이슈까지, 번호마다의 제목. 아직 모르는 것은 나오지 않는다.
    fun findAll(repository: RepositoryRef, numbers: Collection<Int>): Map<Int, String> = issueTitleRepository.findAll(repository, numbers)

    // GitHub에서 읽은 김에 적어 둔다. 바뀐 것만 적는다.
    fun remember(repository: RepositoryRef, issues: List<ListedIssue>) = remember(repository, issues.associate { it.number to it.title })

    // 번호마다의 제목. GitHub는 이슈와 PR에 번호를 이어 매겨, PR의 제목도 함께 적는다.
    fun remember(repository: RepositoryRef, titles: Map<Int, String>) {
        val known: Map<Int, String> = issueTitleRepository.findAll(repository, titles.keys)
        titles.forEach { (number, read) ->
            val title: String? = shorten(read).ifEmpty { null }
            if (title == null || known[number] != title) issueTitleRepository.save(repository, number, title, Instant.now(clock))
        }
    }

    // GitHub에서 찾지 못했다. 곧바로 다시 묻지 않게 적는다.
    fun rememberMissing(repository: RepositoryRef, number: Int) = issueTitleRepository.save(repository, number, null, Instant.now(clock))

    private fun shorten(title: String): String {
        val visible: String = title.withoutTagCharacters().trim()
        return visible.substring(0, visible.offsetByCodePoints(0, minOf(MAX_LENGTH, visible.codePointCount(0, visible.length))))
    }

    companion object {
        private const val MAX_LENGTH = 300
    }
}
