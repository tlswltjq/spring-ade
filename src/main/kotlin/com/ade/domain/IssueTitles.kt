package com.ade.domain

import com.ade.storage.IssueTitleRepository
import org.springframework.stereotype.Component

// 적어 둔 이슈의 제목을 읽고 적는다. 제목은 누구나 지을 수 있는 글이다. 보여 주는 데만 쓰고 agent에 넘기지 않는다.
@Component
class IssueTitles(
    private val issueTitleRepository: IssueTitleRepository,
) {
    // 아직 모르는 것은 나오지 않는다.
    fun findAll(tasks: Collection<Task>): Map<TaskId, String> = tasks.groupBy { it.repository.key }.values.flatMap { group ->
        val titles: Map<Int, String> = issueTitleRepository.findAll(group.first().repository, group.map { it.issueNumber }.toSet())
        group.mapNotNull { task -> titles[task.issueNumber]?.let { task.id to it } }
    }.toMap()

    // GitHub에서 읽은 김에 적어 둔다. 바뀐 것만 적는다.
    fun remember(repository: RepositoryRef, issues: List<ListedIssue>) {
        val known: Map<Int, String> = issueTitleRepository.findAll(repository, issues.map { it.number })
        issues.forEach {
            val title: String? = shorten(it.title).ifEmpty { null }
            if (known[it.number] != title) issueTitleRepository.save(repository, it.number, title)
        }
    }

    // GitHub에 없는 이슈다. 다시 묻지 않게 적는다.
    fun rememberMissing(repository: RepositoryRef, number: Int) = issueTitleRepository.save(repository, number, null)

    private fun shorten(title: String): String {
        val visible: String = title.withoutTagCharacters().trim()
        return visible.substring(0, visible.offsetByCodePoints(0, minOf(MAX_LENGTH, visible.codePointCount(0, visible.length))))
    }

    companion object {
        private const val MAX_LENGTH = 300
    }
}
