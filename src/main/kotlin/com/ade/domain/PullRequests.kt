package com.ade.domain

// GitHub의 PR. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface PullRequests {
    // 작업의 branch로 연 PR의 주소. 닫혔거나 병합된 PR도 찾는다. 없으면 null이다.
    fun find(task: Task): String?

    // 작업의 branch에서 기준 branch로 PR을 열고 주소를 돌려준다. GitHub가 거절하면 PullRequestRejectedException이다. 다시 해도 같다.
    fun open(task: Task, title: String, body: String): String

    // 그 기준 branch로 보낸 열린 PR 모두. 누가 연 것이든 든다.
    fun findOpen(repository: RepositoryRef, baseBranch: String): List<OpenPullRequest>

    // 지금의 PR을 읽는다.
    fun read(repository: RepositoryRef, number: Int): PullRequestSnapshot

    // 서버가 만든 branch로 연 PR의 주소. 닫히거나 병합된 것도 찾고, 없으면 null이다.
    fun find(repository: RepositoryRef, branch: String): String?

    // branch에서 baseBranch로 PR을 열고 주소를 돌려준다. 거절하면 PullRequestRejectedException이다.
    fun open(repository: RepositoryRef, branch: String, baseBranch: String, title: String, body: String): String

    // PR의 commit 가운데 서버가 만들지 않은 것의 수. 기준 branch를 합친 commit은 세지 않는다.
    fun countPersonCommits(repository: RepositoryRef, number: Int): Int

    // PR의 commit 가운데 사람이 기준 branch를 합친 것의 수. 서버가 했거나 서버가 GitHub에 시킨 것은 세지 않는다.
    fun countPersonMerges(repository: RepositoryRef, number: Int): Int

    // PR이 바꾼 파일 모두.
    fun findFiles(repository: RepositoryRef, number: Int): List<ChangedFile>

    // 기준 branch와 갈라진 뒤 그 commit까지 바뀐 파일. findFiles와 달리 읽는 사이에 PR의 commit이 바뀌어도 그 commit의 것이다. MAX_CHANGES개까지만 온다.
    fun findChanges(repository: RepositoryRef, baseBranch: String, headCommit: String): List<ChangedFile>

    // PR의 commit이 기준 branch의 지금보다 얼마나 뒤처졌는지.
    fun compareToBase(repository: RepositoryRef, baseBranch: String, headCommit: String): BaseComparison

    // 기준 branch를 PR의 branch에 합치게 한다. GitHub가 뒤이어 commit을 더한다. PR의 마지막 commit이 headCommit이 아니면 하지 않는다. 거절했으면 그 이유, 아니면 null이다.
    fun updateBranch(repository: RepositoryRef, number: Int, headCommit: String): String?

    // PR의 마지막 commit이 headCommit일 때만 병합한다. 답을 받지 못했으면 GitHubUnavailableException이고, 병합했는지는 다시 읽어야 안다.
    fun merge(repository: RepositoryRef, number: Int, headCommit: String, method: MergeMethod, title: String, message: String): MergeResult

    // 병합하지 않고 닫는다. 이미 닫았으면 그대로다. branch는 지우지 않는다.
    fun close(repository: RepositoryRef, number: Int)

    companion object {
        // GitHub가 commit 둘을 견줄 때 알려 주는 파일의 수.
        const val MAX_CHANGES = 300
    }
}

class ChangedFile(
    val path: String,
    // 이름을 바꿨으면 전의 경로.
    val previousPath: String?,
    val removed: Boolean,
    // 더한 줄과 지운 줄.
    val lines: Int,
    // 바뀐 내용. 이미지 같은 파일이거나 너무 크면 없다.
    val patch: String?,
)

class BaseComparison(
    // 기준 branch의 마지막 commit.
    val baseCommit: String,
    // 기준 branch에는 있고 PR에는 없는 commit의 수.
    val behind: Int,
)

enum class MergeMethod {
    // PR의 commit을 모두 남기고 병합 commit을 하나 더한다.
    MERGE,
    // PR을 commit 하나로 만든다.
    SQUASH,
}

sealed interface MergeResult {
    class Merged(val commit: String) : MergeResult

    // 그사이 PR의 commit이나 기준 branch가 바뀌었다. 다시 보면 된다.
    data object Moved : MergeResult

    class Refused(val reason: String) : MergeResult
}
