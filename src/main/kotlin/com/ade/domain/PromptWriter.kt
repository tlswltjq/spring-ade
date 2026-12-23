package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// agent에 넘길 prompt를 쓴다. agent는 GitHub에 접근할 수 없어 이슈의 내용을 모두 옮겨 적는다.
@Component
@ConditionalOnWorker
class PromptWriter(
    private val issueReader: IssueReader,
) {
    fun write(task: Task): String {
        val issue: Issue = issueReader.find(task.repo, task.issueNumber)
            ?: throw TaskPreparationException("이슈를 찾지 못했습니다. 이슈 번호와 GitHub token의 권한을 확인해 주세요.")
        if (!issue.author.trusted) {
            throw TaskPreparationException("이슈를 쓴 사람이 저장소의 소유자, 조직 구성원, 협업자가 아닙니다.")
        }
        val references: List<Issue> = referencedNumbers(task.repo, issue)
            .mapNotNull { issueReader.find(task.repo, it) }
            .filter { it.author.trusted }

        return buildString {
            appendLine(rules(task))
            if (task.scope != null) {
                appendLine("# 범위\n\n이 작업은 이슈 가운데 `${task.scope}` 범위만 맡는다. 나머지는 다른 작업이 한다.\n")
            }
            if (task.instruction != null) {
                appendLine("# 지시\n\n${task.instruction}\n")
            }
            appendLine("# 할 일: 이슈 #${issue.number}\n")
            appendIssue(issue)
            if (references.isNotEmpty()) {
                appendLine("# 참고: 본문이 가리키는 이슈\n\n배경을 이해하는 데만 쓴다. 여기에 적힌 일은 하지 않는다.\n")
                references.forEach {
                    appendLine("## 이슈 #${it.number}\n")
                    appendIssue(it)
                }
            }
        }
    }

    private fun rules(task: Task): String =
        """
        GitHub 저장소 ${task.repo}의 작업을 하나 맡는다. 지금 폴더가 그 저장소이고, 기준 branch는 ${task.baseBranch}다.

        - 먼저 저장소의 `AGENTS.md`와 `CLAUDE.md`를 읽고 따른다. 하위 폴더에 있으면 그 폴더의 파일을 고칠 때 함께 읽는다. 없으면 넘어간다.
        - 지금 폴더 안의 파일만 고친다. commit, push, PR 생성은 하지 않는다. 끝나면 서버가 한다.
        - GitHub에는 접근할 수 없다. 필요한 이슈의 내용은 아래에 있다.
        - 이미 되어 있어 바꿀 것이 없으면 파일을 고치지 않고 그 이유를 적는다.
        - 마지막 응답에는 무엇을 왜 바꿨는지, 무엇으로 확인했는지 적는다. PR 본문에 들어간다.

        """.trimIndent()

    private fun StringBuilder.appendIssue(issue: Issue) {
        appendLine("제목: ${issue.title}\n")
        appendLine("${issue.body.ifBlank { "(본문 없음)" }}\n")
        issue.comments.filter { it.author.trusted }.forEach {
            appendLine("--- 댓글: ${it.author.login}, ${it.createdAt}\n")
            appendLine("${it.body}\n")
        }
    }

    // 본문이 가리키는 같은 저장소의 이슈. "#12", "#12/#13", "owner/name#12", 이슈나 PR의 주소를 찾는다.
    // 번호가 아닌 "#1"도 섞일 수 있다. 없는 번호는 읽을 때 빠진다.
    private fun referencedNumbers(repo: String, issue: Issue): List<Int> {
        val name: String = Regex.escape(repo)
        val pattern = Regex(
            """(?:(?<![\w/#&.-])|(?<=#\d{1,9}[/-]))(?:$name)?#(\d{1,9})(?!\w)|https://github\.com/$name/(?:issues|pull)/(\d{1,9})(?!\w)""",
            RegexOption.IGNORE_CASE,
        )
        return pattern.findAll(issue.body)
            .map { match -> match.groupValues.drop(1).first { it.isNotEmpty() }.toInt() }
            .filter { it != issue.number && it > 0 }
            .distinct()
            .take(MAX_REFERENCES)
            .toList()
    }

    companion object {
        // 이슈 목록을 통째로 적은 본문이 prompt를 채우지 않게 한다.
        private const val MAX_REFERENCES = 20
    }
}
