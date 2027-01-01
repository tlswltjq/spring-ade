package com.ade.domain

import java.nio.file.Path
import org.springframework.util.unit.DataSize

// 작업 하나가 쓰는 작업 공간. agent는 이 폴더의 파일만 고친다.
class Workspace(
    val directory: Path,
    // 이 폴더에 checkout된 branch.
    val branch: String,
    // agent에게 보여 줄 git 저장소. 시작한 commit 하나만 들어 있다. 서버의 clone과 이어져 있지 않다.
    val gitDirectory: Path,
    // PR이 기준 branch와 충돌하는데 submodule 때문에 합치지 못했다. 사람이 합쳐야 한다. 만든 직후(prepare)에만 안다.
    val leavesConflict: Boolean = false,
)

// PR과 기준 branch의 충돌. 둘을 합친 작업 공간에서 agent가 푼다.
class MergeConflict(
    // 무엇이 충돌했는지 git이 알려 준 글. 한 줄에 하나다. 예: CONFLICT (content): Merge conflict in README.md
    val description: String,
    // 충돌한 곳의 표시("<<<<<<<")가 아직 남은 파일. 한쪽이 지운 파일처럼 표시가 없는 충돌은 풀었는지 알 수 없어 들지 않는다.
    val unresolvedFiles: List<String>,
)

// 작업 공간을 만들고, 바뀐 것을 내보내고, 지운다. 구현은 storage에 둔다.
interface WorkspaceManager {
    // 작업에 저장된 기준 branch의 최신 commit에서 시작하는 작업 공간을 만든다. 같은 작업의 것이 남아 있으면 치우고 새로 만든다.
    // fix가 있으면 기준 branch가 아니라 PR의 마지막 commit에서 시작한다. 그것이 고치려던 commit이 아니면 FixDroppedException이다.
    // 이때 agent에게 보여 줄 git 저장소에는 PR이 갈라져 나온 commit도 branch PULL_REQUEST_BASE로 들어 있다.
    // 사람이 시킨 것이고 PR이 기준 branch와 충돌하면, 둘을 합쳐 충돌한 곳을 표시한 채로 시작한다(findConflict).
    // 이때 PULL_REQUEST_BASE는 기준 branch의 최신 commit이고, PR의 마지막 commit은 branch PULL_REQUEST_HEAD다.
    // keepChanges면 남아 있는 작업 공간을 고친 것까지 그대로 쓴다. 시작할 commit이 그때와 다르거나 작업 공간이 없으면 새로 만든다.
    // allowMovedBase면 그사이 기준 branch가 앞서갔어도 시작한 commit에서 이어 쓴다. 사람의 답을 오래 기다린 때다.
    fun prepare(task: Task, fix: TaskFix? = null, keepChanges: Boolean = false, allowMovedBase: Boolean = false): Workspace

    // 작업 공간이 남아 있는 작업.
    fun findAll(): List<TaskId>

    // 만들어 둔 작업 공간이 남아 있는지. 서버를 멈춘 사이에 지워졌을 수 있다.
    fun exists(task: Task): Boolean

    // 마지막 시도(last)에서 agent가 끝낸 결과가 작업 공간에 남아 있는지. 남아 있으면 agent를 다시 실행하지 않고 그 뒤의 일부터 한다.
    fun hasResult(task: Task, last: AttemptRecord?): Boolean = last?.isReusableFor(task) == true && exists(task)

    // 만들어 둔 작업 공간을 돌려준다.
    fun get(task: Task): Workspace

    // 만들어 둔 작업 공간이 시작한 commit. agent가 바꿀 수 없다.
    fun startCommit(task: Task): String

    // 기준 branch와 합쳐 시작한 작업 공간이면 그 충돌을 돌려준다. 아니면 null이다.
    fun findConflict(task: Task): MergeConflict?

    // 시작한 뒤 바뀐 파일의 경로. 만들거나 지운 파일도 든다. 저장소의 .gitignore가 빼는 파일과 submodule의 변경은 들지 않는다.
    // 기준 branch와 합쳐 시작했으면 기준 branch와 다른 파일이다. PR이 전에 바꾼 것도 든다. agent가 아무것도 고치지 않았으면 비어 있다.
    // push할 때도 이 파일만 commit한다.
    fun changedFiles(task: Task): List<String>

    // 시작한 뒤 agent나 검증이 고친 파일의 경로. 기준 branch와 합쳐 시작했을 때만 changedFiles와 다르다. PR이 전에 바꾼 것은 들지 않는다.
    fun editedFiles(task: Task): List<String>

    // 고친 파일(editedFiles) 가운데 files에 없는 것을 시작한 내용으로 되돌린다. 새로 생긴 것은 지운다.
    // 실패한 검증이 남긴 것(예: crash 기록)을 치우는 데 쓴다. 두면 이어서 고친 결과에 섞여 push된다.
    fun discardChangesExcept(task: Task, files: List<String>)

    // 저장소의 .gitignore가 빼는 파일을 지운다. 예: build 결과
    fun removeIgnoredFiles(task: Task)

    // 바뀐 파일을 commit 하나로 만들어 작업의 branch에 push한다. 이미 push한 것이 있으면 대신한다. push한 commit을 돌려준다. 바뀐 파일이 없으면 아무것도 하지 않고 null이다.
    // 내보내면 안 되는 것이 들어 있으면 ChangeRejectedException이다.
    // fix가 있으면 대신하지 않고 PR의 마지막 commit 뒤에 더한다. 기준 branch와 합쳐 시작했으면 둘을 합친 commit이다. 그사이 다른 commit이 더해졌으면 아무것도 바꾸지 않고 FixDroppedException이다.
    fun push(task: Task, message: String, fix: TaskFix? = null): String?

    // 시작한 commit 뒤의 변경분을 patch로 모은다. 일반 텍스트 파일만 담고, 담을 수 없는 것이 하나라도 있거나 maxBytes를 넘으면 전부 담지 않는다(Rejected).
    // .gitignore가 빼는 파일은 변경분이 아니라 담지 않는다. index를 바꾸므로 작업 공간을 지우기 직전에만 부른다.
    fun collectUnfinished(task: Task, maxBytes: Int): CollectedChanges

    // PR에 이미 있는 이 고치기의 commit. 없으면 null이다. push한 뒤 저장하기 전에 끊겼으면 있다. 그 뒤에 사람이 commit을 더했어도 찾는다.
    fun findPushed(task: Task, fix: TaskFix): String?

    // 서버를 시작할 때 부른다. 지난번 서버와 함께 끝나지 않은 git이 남긴 것을 치운다. 두면 다음 git이 실패한다.
    fun cleanUp()

    // 작업 공간을 지운다. 없으면 아무것도 하지 않는다.
    fun remove(task: Task)

    // DB에 없는 작업의 것까지 작업 공간을 모두 지운다. 작업 공간을 쓰는 것이 아무것도 없을 때만 부른다.
    fun removeAll()

    // 작업 공간이 있는 디스크에 남은 자리.
    fun freeSpace(): DataSize

    companion object {
        const val PULL_REQUEST_BASE = "pr-base"
        const val PULL_REQUEST_HEAD = "pr-head"
    }
}

// 작업 공간을 모아 두는 폴더. 설정 ade.workspace.root에서 만든다(AdeConfiguration).
class WorkspaceRoot(val path: Path)
