package com.ade.domain

import java.time.Instant

// 기준 branch와 충돌한 PR을 견준 것. worker가 한 번 만들어 적고, 화면은 읽기만 한다.
class ConflictComparison(
    val taskId: TaskId,
    // GitHub에서 읽지 못했으면 없다.
    val commits: ComparedCommits?,
    // 견주지 못했으면 없고, 까닭이 failure에 있다.
    val changes: ComparedChanges?,
    val failure: String?,
    // 이 두 commit을 견주다 실패한 횟수.
    val failures: Int,
    val comparedAt: Instant,
    // 두 commit이 GitHub의 마지막 것임을 마지막으로 본 때.
    val checkedAt: Instant,
) {
    // 두 commit 가운데 하나가 바뀔 때까지 다시 견주지 않는다.
    val isGivenUp: Boolean get() = failures >= MAX_FAILURES

    companion object {
        // 같은 두 commit이면 대개 다시 해도 같다. 디스크가 찼던 것처럼 잠깐의 일일 수 있어 몇 번은 더 해 본다.
        private const val MAX_FAILURES = 3
    }
}

// 견준 두 commit. 하나라도 바뀌면 다시 견준다.
data class ComparedCommits(
    val base: String,
    val head: String,
)

// 견준 결과. 글은 저장소의 것이고, 상한을 넘으면 자르고 얼마나 잘랐는지 적는다. table conflict_comparison에 JSON으로 적으므로 이름을 바꾸면 옛것을 읽지 못한다.
class ComparedChanges(
    // PR이 갈라져 나온 commit.
    val ancestor: String,
    // 부딪힌 파일. git이 합쳐 보니 부딪히지 않으면 비어 있다.
    val conflicts: List<ConflictedFile>,
    val omittedConflicts: Int,
    // 부딪히지 않았고, PR을 병합해야 기준 branch에 들어가는 파일.
    val others: List<UnmergedFile>,
    val omittedOthers: Int,
    // PR이 갈라져 나온 뒤 기준 branch에 들어와 부딪힌 파일을 바꾼 것. 새 것부터다.
    val landed: List<LandedCommit>,
    val moreLanded: Boolean,
    // PR이 더하거나 지운 것이 기준 branch에 이미 모두 있다. 확실할 때만 true다.
    val contained: Boolean,
)

class ConflictedFile(
    val path: String,
    val kind: ConflictKind,
    val regions: List<ConflictedRegion>,
    val omittedRegions: Int,
    // 부딪힌 구간 밖의 변경. 양쪽이 고쳤으면 기준 branch에 없는 PR의 변경이고, 한쪽이 지웠으면 지우지 않은 쪽의 변경이다.
    val patch: ComparedText?,
    // PR의 변경이 이 파일에는 이미 모두 있다. 이름이나 실행 권한을 바꾼 것도 본다.
    val contained: Boolean,
    // 구간의 글을 보이지 못한 까닭.
    val hidden: HiddenReason? = null,
    // OTHER일 때 git이 알려 준 글.
    val detail: String? = null,
    // 한쪽(renamedBy)만 이름을 바꿨으면 갈라져 나올 때의 경로. 다른 쪽에는 이 이름으로 있거나 지워졌다.
    val previousPath: String? = null,
    val renamedBy: ConflictSide? = null,
    // PR이 실행 권한이나 파일의 종류를 바꿨다.
    val modeChanged: Boolean = false,
    // 양쪽의 줄바꿈 문자가 다르다(CRLF와 LF). 글이 같은 줄도 다른 줄이 된다.
    val mixedLineEndings: Boolean = false,
)

enum class ConflictSide {
    BASE,
    PULL_REQUEST,
}

enum class ConflictKind {
    // 같은 곳을 다르게 고쳤다.
    BOTH_CHANGED,
    // 같은 이름의 파일을 저마다 더했다.
    BOTH_ADDED,
    DELETED_IN_PULL_REQUEST,
    DELETED_IN_BASE,
    // 이름을 바꾼 것처럼 구간으로 나눌 수 없는 충돌.
    OTHER,
}

enum class HiddenReason {
    BINARY,
    // UTF-8이 아닌 글.
    ENCODING,
    TOO_BIG,
    SUBMODULE,
    // 보여 줄 수 있는 양을 넘었다.
    OMITTED,
    // git이 부딪힌다고 했지만 어느 구간인지 나누지 못했다.
    UNSPLIT,
    // 내용은 그대로고 실행 권한만 바뀌었다.
    MODE_ONLY,
}

// 부딪힌 구간 하나.
class ConflictedRegion(
    val base: ComparedText,
    val ancestor: ComparedText,
    val head: ComparedText,
    // 다른 쪽에 없는 줄의 수. 빈 줄은 세지 않는다. 글을 잘랐어도 모두 센다.
    val baseOnly: Int,
    val headOnly: Int,
    val contained: Boolean,
) {
    companion object {
        fun of(base: List<String>, ancestor: List<String>, head: List<String>, toText: (List<ComparedLine>) -> ComparedText): ConflictedRegion {
            val (inBase: Set<String>, inHead: Set<String>) = base.toSet() to head.toSet()
            val baseLines: List<ComparedLine> = base.map { ComparedLine(it, it.isNotBlank() && it !in inHead) }
            val headLines: List<ComparedLine> = head.map { ComparedLine(it, it.isNotBlank() && it !in inBase) }
            return ConflictedRegion(
                toText(baseLines), toText(ancestor.map { ComparedLine(it) }), toText(headLines),
                baseLines.count { it.only }, headLines.count { it.only }, contains(base, ancestor, head),
            )
        }

        // PR 쪽의 줄이 순서대로 모두 기준 branch 쪽에 있고, PR이 지운 줄은 기준 branch 쪽에도 남아 있지 않다. 빈 줄은 보지 않는다.
        private fun contains(base: List<String>, ancestor: List<String>, head: List<String>): Boolean {
            val rest: Iterator<String> = base.iterator()
            val keeps: Boolean = head.filter { it.isNotBlank() }.all { line -> rest.asSequence().any { it == line } }
            val removed: List<String> = ancestor.filter { it.isNotBlank() }.distinct().filter { line -> head.count { it == line } < ancestor.count { it == line } }
            return keeps && removed.all { line -> base.count { it == line } <= head.count { it == line } }
        }
    }
}

class ComparedText(
    val lines: List<ComparedLine>,
    val omittedLines: Int = 0,
)

class ComparedLine(
    val text: String,
    // 다른 쪽에는 없는 줄. 변경(patch)이면 더하거나 지운 줄.
    val only: Boolean = false,
)

// PR을 병합해야 기준 branch에 들어가는 파일.
class UnmergedFile(
    val path: String,
    // 이름을 바꿨으면 전의 경로.
    val previousPath: String?,
    val change: FileChange,
    val patch: ComparedText?,
    val hidden: HiddenReason? = null,
)

enum class FileChange {
    ADDED,
    MODIFIED,
    DELETED,
    RENAMED,
}

class LandedCommit(
    val commit: String,
    val title: String,
    // 제목에서 읽은 PR의 번호. 적혀 있지 않으면 없다.
    val pullRequest: Int?,
    val committedAt: Instant,
    // 부딪힌 파일 가운데 이 commit이 바꾼 것.
    val paths: List<String>,
)

// 서버가 가진 저장소의 사본으로 견준다. GitHub에서는 읽기만 한다. 테스트에서는 가짜 구현을 쓴다.
// GitHub에 닿지 않으면 GitHubUnavailableException, 다시 해도 같을 까닭이면 ComparisonFailedException이다.
interface ConflictComparisons {
    // 기준 branch와 PR branch의 지금 마지막 commit.
    fun readCommits(task: Task): ComparedCommits

    fun compare(task: Task, commits: ComparedCommits): ComparedChanges
}

// reason은 화면에 그대로 보여 준다.
class ComparisonFailedException(
    val reason: String,
    cause: Exception? = null,
) : RuntimeException(reason, cause)
