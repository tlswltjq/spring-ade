package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ChangeRejectedException
import com.ade.domain.CollectedChanges
import com.ade.domain.CommitAuthor
import com.ade.domain.CommitAuthors
import com.ade.domain.FixCause
import com.ade.domain.FixDroppedException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.MergeConflict
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskPreparationException
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import com.ade.domain.WorkspaceManager.Companion.PULL_REQUEST_BASE
import com.ade.domain.WorkspaceManager.Companion.PULL_REQUEST_HEAD
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils
import org.springframework.util.unit.DataSize

// git 명령 앞에 붙이는 option. 작성자(author)와 커밋한 쪽(committer)이 모두 이것이 된다. 이 컴퓨터의 git 설정에 있는 이름과 email은 쓰지 않는다.
fun CommitAuthor.toGitOptions(): Array<String> = arrayOf("-c", "user.name=$name", "-c", "user.email=$email")

// 저장소의 clone(GitClones)에서 작업마다 worktree를 만든다.
//   <root>/tasks/<작업 id>        작업의 worktree
//   <root>/git/<작업 id>          agent에게 보여 줄 git 저장소
@Component
@ConditionalOnWorker
class GitWorkspaceManager(
    private val clones: GitClones,
    private val credentials: ResourceCredentials,
    private val commitAuthors: CommitAuthors,
    workspaceRoot: WorkspaceRoot,
) : WorkspaceManager {
    private val git: CommandLine = clones.git
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()

    override fun prepare(task: Task, fix: TaskFix?, keepChanges: Boolean, allowMovedBase: Boolean): Workspace = clones.locking(task.repository) {
        val baseBranch: String = clones.fetch(task.repository, task.baseBranch)
        val clone: Path = clones.path(task.repository)
        val base: String = git.run(clone, "rev-parse", "$baseBranch^{commit}").trim()
        val head: String? = fix?.let { fetchPullRequest(task, it) }
        var leavesConflict = false
        val keptBase: String? = if (keepChanges && exists(task)) findKeptBase(task, base, head, allowMovedBase) else null
        if (keptBase != null) {
            // agent가 바꿨을 수 있어 새로 만든다.
            FileSystemUtils.deleteRecursively(agentGitPath(task))
        } else {
            remove(task)
            Files.createDirectories(worktreePath(task).parent)
            // CI가 실패한 것은 충돌과 상관없이 고칠 수 있다. 기준 branch를 합치는 것은 사람이 시켰을 때와, 서버가 충돌을 풀려고 시작했을 때만 한다.
            val merges: Boolean = fix?.cause is FixCause.ReviewRequest || fix?.cause is FixCause.Conflict
            clones.loggedInGit(task.repository).run(clone, "worktree", "add", "--no-track", "-b", task.branchName, worktreePath(task).toString(), if (merges) base else head ?: base)
            if (merges) leavesConflict = !merge(task, base, checkNotNull(head))
        }
        createAgentGit(task, head, keptBase ?: base)
        Workspace(worktreePath(task), task.branchName, agentGitPath(task), leavesConflict)
    }

    // 남아 있는 작업 공간이 시작한 기준 branch의 commit. 이어 쓸 수 없으면 null이다. PR을 고치는 것이면 PR의 commit은 늘 그대로여야 한다.
    private fun findKeptBase(task: Task, base: String, head: String?, allowMovedBase: Boolean): String? {
        val merge: Merge? = findMerge(task)
        val start: String = gitInWorktree(task, "rev-parse", "HEAD").trim()
        val startedFrom: String = when {
            merge != null -> merge.base.takeIf { merge.head == head }
            head != null -> base.takeIf { start == head }
            else -> start
        } ?: return null
        return startedFrom.takeIf { it == base || allowMovedBase }
    }

    // 기준 branch의 commit에 있는 작업 공간에 PR을 합친다. 충돌하지 않으면 PR의 마지막 commit으로 옮긴다.
    // 충돌하면 표시가 든 그대로를 commit으로 만들어 ref에 두고(Merge), 작업 공간은 기준 branch의 commit에 둔다. 그러면 바뀐 것이 새 기준 branch에서 본 PR의 변경이 된다.
    // submodule이 충돌하면 합치지 않고 false다. 어느 commit을 가리킬지는 agent가 바꿀 수 없다.
    // agent가 아직 건드리지 않은 작업 공간이라 git add를 써도 된다.
    private fun merge(task: Task, base: String, head: String): Boolean {
        val loggedInGit: CommandLine = clones.loggedInGit(task.repository)
        val merged: CommandOutput = loggedInGit.runBounded(
            worktreePath(task), *inWorktree(task), *LOCAL_AUTHOR, "-c", "merge.conflictStyle=merge", "-c", "rerere.enabled=false", "-c", "core.quotePath=false", "merge", "--no-commit", "--no-ff", head,
            maxBytes = MAX_CHANGE_BYTES, successCodes = setOf(0, 1),
        )
        val unmerged: List<IndexEntry> = readIndex(task, "--unmerged")
        if (unmerged.isEmpty() || unmerged.any { it.isSubmodule }) {
            loggedInGit.run(worktreePath(task), *inWorktree(task), "reset", "--quiet", "--hard", head)
            return unmerged.isEmpty()
        }
        gitInWorktree(task, "add", "--all")
        val conflicts: String = (merged.text.lines().filter { it.startsWith("CONFLICT") } + describeUnmarked(unmerged, readIndex(task))).joinToString("\n")
        val commit: String = gitInWorktree(task, *LOCAL_AUTHOR, "commit-tree", gitInWorktree(task, "write-tree").trim(), "-p", base, "-p", head, input = conflicts).trim()
        gitInWorktree(task, "update-ref", mergeRef(task), commit)
        // index는 합친 그대로 둔다. PR에 있는 파일이면 .gitignore가 빼는 것도 잃지 않는다.
        gitInWorktree(task, "merge", "--quit")
        return true
    }

    private class IndexEntry(val path: String, val blob: String, val stage: Int, val isSubmodule: Boolean)

    // "종류 내용 단계<tab>경로". 충돌한 파일은 단계마다 나온다. 2가 기준 branch, 3이 PR이다.
    private fun readIndex(task: Task, vararg options: String): List<IndexEntry> =
        gitInWorktree(task, "ls-files", "--stage", "-z", *options).split('\u0000').filter { it.isNotEmpty() }.map {
            val (mode: String, blob: String, stage: String) = it.substringBefore('\t').split(' ')
            IndexEntry(it.substringAfter('\t'), blob, stage.toInt(), isSubmodule = mode == "160000")
        }

    // git은 이미지처럼 합칠 수 없는 파일이나 한쪽이 지운 파일을 표시 없이 한쪽의 것으로 둔다. 모르고 넘어가면 다른 쪽의 변경이 사라진다.
    private fun describeUnmarked(unmerged: List<IndexEntry>, merged: List<IndexEntry>): List<String> {
        val blobs: Map<String, String> = merged.associate { it.path to it.blob }
        return unmerged.groupBy { it.path }.mapNotNull { (path, stages) ->
            when (blobs[path]) {
                null -> null
                stages.find { it.stage == 2 }?.blob -> "표시 없음: $path 에는 지금 기준 branch의 내용이 있다"
                stages.find { it.stage == 3 }?.blob -> "표시 없음: $path 에는 지금 PR의 내용이 있다"
                else -> null
            }
        }
    }

    // 충돌한 채로 시작한 작업 공간의 처음 상태. commit은 agent가 볼 git 저장소에도 들어간다.
    private class Merge(val commit: String, val base: String, val head: String, val conflicts: String)

    private fun findMerge(task: Task): Merge? {
        val clone: Path = clones.path(task.repository)
        if (git.run(clone, "for-each-ref", mergeRef(task)).isEmpty()) return null
        val lines: List<String> = git.run(clone, "log", "-1", "--format=%H%n%P%n%B", mergeRef(task)).trim().lines()
        val (base: String, head: String) = lines[1].split(' ')
        return Merge(lines[0], base, head, lines.drop(2).joinToString("\n"))
    }

    private fun mergeRef(task: Task): String = "refs/ade/merges/${task.id.value}"

    override fun findConflict(task: Task): MergeConflict? = findMerge(task)?.let { MergeConflict(it.conflicts, findUnresolved(task, it)) }

    // 닫는 표시에는 PR의 commit이 적혀 있어 다른 글과 섞이지 않는다. 파일을 옮겼을 수 있어 바뀐 파일을 모두 본다.
    // 여는 표시와 가운데 줄은 문서에 원래 있을 수 있다. 합칠 때 표시가 든 파일에서, git이 넣은 것을 뺀 수보다 많을 때만 남은 것으로 본다.
    private fun findUnresolved(task: Task, merge: Merge): List<String> {
        val marked: CommandOutput = git.runBounded(
            clones.path(task.repository), "grep", "--name-only", "-z", "-I", "-G", "-e", "^>>>>>>>* ${merge.head}", merge.commit, maxBytes = MAX_CHANGE_BYTES, successCodes = setOf(0, 1),
        )
        val markedFiles: Set<String> = marked.text.split('\u0000').filter { it.isNotEmpty() }.map { it.removePrefix("${merge.commit}:") }.toSet()
        val closing = Regex(">{7,} ${merge.head}")
        return (markedFiles + changes(task).map { it.path }).filter { path ->
            val file: Path = worktreePath(task).resolve(path)
            // agent가 지웠거나 다른 것으로 바꿨으면 표시도 없다.
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return@filter false
            // 너무 큰 파일은 한 줄로 되어 있을 수 있어 읽지 않는다. push할 때 막는다.
            if (Files.size(file) > MAX_CHANGE_BYTES) return@filter false
            val left: Markers = Files.newBufferedReader(file, Charsets.ISO_8859_1).use { Markers.of(it.lineSequence(), closing) }
            if (left.closing > 0) return@filter true
            if (path !in markedFiles) return@filter false
            val start: Markers = git.runBounded(clones.path(task.repository), "cat-file", "blob", "${merge.commit}:$path", maxBytes = MAX_CHANGE_BYTES).text.let { Markers.of(it.lineSequence(), closing) }
            // git은 충돌한 곳마다 세 가지를 하나씩 넣는다.
            left.others.zip(start.others).any { (now, before) -> now > before - start.closing }
        }
    }

    // 표시와 같은 줄의 수. others는 OPENING_MARKERS의 순서다.
    private class Markers(val closing: Int, val others: List<Int>) {
        companion object {
            fun of(lines: Sequence<String>, closing: Regex): Markers {
                var closed = 0
                val others: MutableList<Int> = OPENING_MARKERS.map { 0 }.toMutableList()
                lines.forEach { line ->
                    if (closing.matchesAt(line, 0)) closed++
                    OPENING_MARKERS.forEachIndexed { index, marker -> if (marker.matches(line)) others[index]++ }
                }
                return Markers(closed, others)
            }
        }
    }

    // PR의 branch를 받고 마지막 commit을 돌려준다.
    private fun fetchPullRequest(task: Task, fix: TaskFix): String {
        if (readHead(task) != fix.headCommit) throw FixDroppedException(MOVED)
        return fix.headCommit
    }

    // 밖에서 연 PR은 branch의 이름을 서버가 정하지 않아 번호로 받는다.
    private fun readHead(task: Task): String {
        val fetched: String = if (task.kind == TaskKind.REVIEW) clones.fetchPullRequest(task.repository, task.issueNumber) else clones.fetch(task.repository, task.branchName, label = "PR의 브랜치")
        return git.run(clones.path(task.repository), "rev-parse", fetched).trim()
    }

    // 지우다 멈췄으면 agent의 git 저장소만 남아 있을 수 있다(remove).
    override fun findAll(): List<TaskId> = listOf("tasks", "git").map { root.resolve(it) }.filter { Files.isDirectory(it) }
        .flatMap { it.listDirectoryEntries() }.map { TaskId(it.name) }.distinct()

    override fun exists(task: Task): Boolean =
        Files.isDirectory(worktreePath(task)) && Files.isDirectory(gitDirectory(task))

    override fun get(task: Task): Workspace = Workspace(worktreePath(task), task.branchName, agentGitPath(task))

    override fun startCommit(task: Task): String = gitInWorktree(task, "rev-parse", "HEAD").trim()

    override fun changedFiles(task: Task): List<String> = changes(task).map { it.path }.distinct()

    override fun editedFiles(task: Task): List<String> {
        val merge: Merge? = findMerge(task)
        restoreIndex(task, merge)
        return readStatus(task).filter { merge == null || it.edited }.map { it.change.path }.distinct()
    }

    // 합쳐 시작했으면 index를 처음 상태로 되돌린다. push하다 멈췄으면 agent가 고친 것이 들어 있다.
    private fun restoreIndex(task: Task, merge: Merge?) {
        if (merge != null) gitInWorktree(task, "read-tree", "-m", merge.commit)
    }

    private class Change(val path: String, val deleted: Boolean)

    private fun changes(task: Task): List<Change> {
        val merge: Merge? = findMerge(task)
        restoreIndex(task, merge)
        val entries: List<StatusEntry> = readStatus(task)
        // 합쳐 시작한 그대로면 agent는 아무것도 고치지 않은 것이다.
        return if (merge == null || entries.any { it.edited }) entries.map { it.change } else emptyList()
    }

    // edited는 작업 공간이 index와 다른지다. index는 시작한 내용이라, 다르면 agent나 검증이 바꾼 것이다.
    private class StatusEntry(val change: Change, val edited: Boolean)

    private fun readStatus(task: Task): List<StatusEntry> =
        // submodule 안은 보지 않는다. 그 안의 .git은 agent가 바꿨을 수 있고, 거기서 git이 실행되면 agent가 적은 명령이 서버에서 돈다.
        gitInWorktree(task, "status", "--porcelain", "-z", "--no-renames", "--untracked-files=all", "--ignore-submodules=all")
            .split('\u0000').filter { it.isNotEmpty() }
            // "XY 경로". X는 시작한 commit과 index를, Y는 index와 작업 공간을 견준 것이다. D가 지운 것이다.
            .map { StatusEntry(Change(path = it.drop(3), deleted = 'D' in it.take(2)), edited = it[1] != ' ') }

    override fun discardChangesExcept(task: Task, files: List<String>) {
        val kept: Set<String> = files.toSet()
        // 치우면 가려져 있던 것이 새로 나올 수 있다(.gitignore가 빼던 파일, .git을 지운 폴더의 안). 더 나오지 않을 때까지 한다.
        repeat(MAX_DISCARDS) {
            val discarded: List<String> = editedFiles(task).filter { it !in kept }
            if (discarded.isEmpty()) return
            discard(task, discarded, kept)
        }
        error("검증이 남긴 파일을 ${MAX_DISCARDS}번 치워도 새로 나온다")
    }

    private fun discard(task: Task, files: List<String>, kept: Set<String>) {
        val start: String = findMerge(task)?.commit ?: "HEAD"
        val tracked: Set<String> = gitInWorktree(task, "ls-tree", "-r", "-z", "--name-only", "--full-tree", start).split('\u0000').toSet()
        val (changed: List<String>, added: List<String>) = files.partition { it in tracked }
        try {
            // 되돌리기 전에 지운다. 폴더로 바뀐 symbolic link를 먼저 되돌리면 그 link를 따라가 다른 파일을 지운다.
            added.forEach { path ->
                val file: Path = worktreePath(task).resolve(path)
                // 폴더는 그 안에 .git이 있는 것이다. 남겨 둘 파일도 있으면 .git만 지운다.
                delete(if (path.endsWith("/") && kept.any { it.startsWith(path) }) file.resolve(".git") else file)
            }
        } finally {
            // 지울 수 없는 파일이 있어도 원래 있던 파일은 되돌린다.
            if (changed.isNotEmpty()) {
                gitInWorktree(
                    task, "--literal-pathspecs", "restore", "--source=$start", "--staged", "--worktree", "--no-recurse-submodules",
                    "--pathspec-from-file=-", "--pathspec-file-nul", input = changed.joinToString("") { "$it\u0000" },
                )
            }
        }
    }

    // symbolic link는 따라가지 않고 link만 지운다. container 안의 경로를 가리켜 여기에는 가리키는 것이 없는 link도 있다.
    private fun delete(path: Path) {
        if (Files.isSymbolicLink(path)) Files.delete(path) else FileSystemUtils.deleteRecursively(path)
    }

    override fun removeIgnoredFiles(task: Task) {
        // -ff는 그 안에 다른 git 저장소가 있어도 지운다.
        gitInWorktree(task, "clean", "--quiet", "-ff", "-d", "-X")
    }

    override fun push(task: Task, message: String, fix: TaskFix?): String? {
        // 검증 명령이 바꾼 파일도 들어가게 다시 찾는다.
        val changes: List<Change> = changes(task)
        if (changes.isEmpty()) return null
        // 폴더가 나오는 것은 그 안에 .git이 있을 때뿐이다. 그대로 넣으면 파일은 빠지고 빈 submodule이 된다.
        if (changes.any { it.path.endsWith("/") }) {
            throw ChangeRejectedException("에이전트가 작업 공간 안에 다른 git 저장소를 만들었습니다.")
        }
        val (deleted: List<Change>, written: List<Change>) = changes.partition { it.deleted }
        // git은 1GB쯤부터 diff를 만들지 못하고 실패하며, 그 전에도 memory를 크게 쓴다. 넣기 전에 본다.
        if (written.any { fileSize(task, it) > MAX_CHANGE_BYTES }) throw ChangeRejectedException(TOO_BIG)
        // git add와 git commit은 쓰지 않는다. submodule 안을 보러 들어가거나, 이 컴퓨터의 서명 설정을 따른다.
        // 지운 것을 먼저 뺀다. 폴더를 지우고 같은 이름의 link를 만들었으면 그 아래의 파일이 없어야 link를 넣을 수 있다.
        gitInWorktree(task, "update-index", "-z", "--force-remove", "--stdin", input = deleted.joinToString("") { "${it.path}\u0000" })
        gitInWorktree(task, "update-index", "-z", "--add", "--stdin", input = written.joinToString("") { "${it.path}\u0000" })
        // 지운 파일의 내용은 push하지 않으므로 읽지 않는다.
        val diff: CommandOutput = git.runBounded(
            worktreePath(task), *inWorktree(task), "diff-index", "--cached", "--patch", "--irreversible-delete", "--text", "--no-ext-diff", "--no-textconv", "HEAD", maxBytes = MAX_CHANGE_BYTES,
        )
        // 다 읽지 않으면 token이 들었는지 알 수 없다.
        if (diff.cut) throw ChangeRejectedException(TOO_BIG)
        // 합칠 때 기준 branch의 것만 남겼으면 다른 것이 없어도 commit해야 충돌이 풀린다.
        val merge: Merge? = findMerge(task)
        if (diff.text.isEmpty() && merge == null) return null
        // agent는 자기가 쓰는 token을 읽을 수 있다. 저장소에 올라가지 않게 막는다. 숨기려고 바꿔 적은 것까지 찾지는 못한다(ResourceCredentials).
        if (credentials.isIn(diff.text)) {
            throw ChangeRejectedException("바뀐 파일에 에이전트의 토큰이 들어 있어 푸시하지 않았습니다. 토큰을 새로 만들어 주세요.")
        }
        val tree: String = gitInWorktree(task, "write-tree").trim()
        // PR에서 보면 자기 branch에 기준 branch를 합친 것이다. 첫 부모가 PR의 commit이다.
        val parents: List<String> = merge?.let { listOf(it.head, it.base) } ?: listOf("HEAD")
        val commit: String = gitInWorktree(task, *commitAuthors.find(task.repository).toGitOptions(), "commit-tree", tree, *parents.flatMap { listOf("-p", it) }.toTypedArray(), input = message).trim()
        val branch = "refs/heads/${task.branchName}"
        // PR을 열기 전에는 이 branch를 서버만 쓴다. push한 뒤 저장하기 전에 서버가 멈췄으면 앞의 commit이 있으므로 덮어쓴다("+").
        // PR을 연 뒤에는 사람도 commit을 더한다. 원격의 branch가 고치려던 commit 그대로일 때만 바꾼다.
        val target: Array<String> = if (fix == null) arrayOf("origin", "+$commit:$branch") else arrayOf("--force-with-lease=$branch:${fix.headCommit}", "origin", "$commit:$branch")
        try {
            clones.locking(task.repository) { clones.runRemote(task.repository, "push", "--quiet", "--no-verify", "--recurse-submodules=no", *target) }
        } catch (e: IllegalStateException) {
            val stale: Boolean = STALE.containsMatchIn(e.message.orEmpty())
            // push를 받는 바로 그 사이에 사람이 commit을 더했으면 원격 저장소가 branch를 바꾸지 못했다고만 한다. 지금의 branch를 다시 본다.
            if (fix != null && (stale || REMOTE_FAILURE.containsMatchIn(e.message.orEmpty()))) {
                findPushed(task, fix)?.let { return it }
                if (stale || clones.locking(task.repository) { readHead(task) } != fix.headCommit) throw FixDroppedException(MOVED)
            }
            val refused: String? = REMOTE_REJECTED.find(e.message.orEmpty())?.groupValues?.get(1)
            val isOutage: Boolean = if (refused == null) clones.isOutage(e) else REMOTE_FAILURE.containsMatchIn(refused)
            if (isOutage) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            if (refused == null) throw e
            // GitHub가 내용을 보고 거절했다. 예: 권한 없이 .github/workflows를 고쳤다. 같은 것을 다시 push해도 같다.
            throw ChangeRejectedException("GitHub가 푸시를 거절했습니다(${refused.take(300)}).")
        }
        return commit
    }

    override fun collectUnfinished(task: Task, maxBytes: Int): CollectedChanges {
        if (findMerge(task) != null) return CollectedChanges.Rejected("기준 브랜치와 합치던 작업 공간은 보관하지 않습니다.")
        val changes: List<Change> = changes(task)
        if (changes.isEmpty()) return CollectedChanges.None
        if (changes.any { it.path.endsWith("/") }) return CollectedChanges.Rejected("작업 공간 안에 다른 git 저장소가 있습니다.")
        if (changes.any { CREDENTIAL_FILE.matches(it.path.substringAfterLast('/')) }) return CollectedChanges.Rejected("인증 정보로 의심되는 파일이 바뀌었습니다.")
        val (deleted: List<Change>, written: List<Change>) = changes.partition { it.deleted }
        val worktree: Path = worktreePath(task)
        val root: Path = worktree.toRealPath()
        var total = 0L
        for (change: Change in written) {
            val file: Path = worktree.resolve(change.path)
            // 파일이나 중간 폴더가 link면 작업 공간 밖의 것을 읽을 수 있다.
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || file.toRealPath() != root.resolve(change.path)) {
                return CollectedChanges.Rejected("링크이거나 일반 파일이 아닌 것이 바뀌었습니다.")
            }
            total += Files.size(file)
            if (total > maxBytes) return CollectedChanges.Rejected(tooBigToKeep(maxBytes))
            if (0.toByte() in Files.readAllBytes(file)) return CollectedChanges.Rejected(BINARY)
        }
        gitInWorktree(task, "update-index", "-z", "--force-remove", "--stdin", input = deleted.joinToString("") { "${it.path}\u0000" })
        gitInWorktree(task, "update-index", "-z", "--add", "--stdin", input = written.joinToString("") { "${it.path}\u0000" })
        // 지운 파일이 link나 submodule이었는지도 본다.
        val modes: List<String> = gitInWorktree(task, "diff-index", "--cached", "--raw", "-z", "--no-renames", "HEAD").split('\u0000')
            .filter { it.startsWith(":") }.flatMap { it.drop(1).split(' ').take(2) }
        if (modes.any { it !in PLAIN_MODES }) return CollectedChanges.Rejected("링크나 submodule이 바뀌었습니다.")
        val diff: CommandOutput = git.runBounded(
            worktree, *inWorktree(task), "diff-index", "--cached", "--patch", "--full-index", "--no-renames", "--no-color", "--no-ext-diff", "--no-textconv",
            "--src-prefix=a/", "--dst-prefix=b/", "HEAD", maxBytes = maxBytes,
        )
        if (diff.cut) return CollectedChanges.Rejected(tooBigToKeep(maxBytes))
        // UTF-8이 아닌 byte는 바꿔 읽으므로(CommandLine) 그대로 되돌릴 수 없다.
        if ('\uFFFD' in diff.text || '\u0000' in diff.text || diff.text.lineSequence().any { it.startsWith("Binary files ") }) return CollectedChanges.Rejected(BINARY)
        if (diff.text.isEmpty()) return CollectedChanges.None
        if (credentials.isIn(diff.text)) return CollectedChanges.Rejected("바뀐 파일에 에이전트의 토큰이 들어 있습니다.")
        return CollectedChanges.Patch(startCommit(task), diff.text)
    }

    private fun tooBigToKeep(maxBytes: Int): String = "변경분이 시도 하나의 보관 용량(${maxBytes shr 20}MiB)을 넘습니다."

    // 고치기는 commit마다 한 번이라, 그 commit 바로 뒤에 서버가 만든 것은 이 고치기의 것뿐이다.
    override fun findPushed(task: Task, fix: TaskFix): String? = clones.locking(task.repository) {
        val head: String = try {
            readHead(task)
        } catch (e: TaskPreparationException) {
            // PR을 병합하고 branch를 지웠으면 이제 알 수 없다. 다른 까닭으로 받지 못했으면 push하지 않은 것으로 보지 않는다.
            if (NO_BRANCH !in e.cause?.message.orEmpty()) throw e
            return@locking null
        }
        // 기준 branch와 합친 것이면 부모가 둘이고, 고치려던 commit이 첫째다.
        // GitHub가 PR에 기준 branch를 합친 커밋도 작성자(author)는 App의 봇이다. 커밋한 쪽(committer)이 GitHub인 것으로 구분한다.
        git.run(clones.path(task.repository), "log", "--format=%H %P %ce %ae", "${fix.headCommit}..$head").lines().map { it.split(' ') }
            .find { it.getOrNull(1) == fix.headCommit && commitAuthors.isOurs(it.last()) && it[it.size - 2] != GITHUB_EMAIL }?.first()
    }

    // link면 가리키는 파일이 아니라 link의 크기다.
    private fun fileSize(task: Task, change: Change): Long =
        Files.readAttributes(worktreePath(task).resolve(change.path), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).size()

    private fun gitInWorktree(task: Task, vararg arguments: String, input: String = ""): String =
        git.run(worktreePath(task), *inWorktree(task), *arguments, input = input)

    // 작업 공간의 .git을 읽지 않고 서버가 아는 위치를 넘긴다. agent가 .git을 바꿨어도 상관없다.
    private fun inWorktree(task: Task): Array<String> = arrayOf("--git-dir=${gitDirectory(task)}", "--work-tree=${worktreePath(task)}")

    // agent가 git status와 git diff를 쓸 수 있게 한다. clone을 그대로 보여 주면 다른 작업의 branch까지 보인다.
    // agent가 이미 고친 작업 공간에서도 부른다. submodule 안을 보러 들어가지 않게 한다. 거기의 .git은 agent가 바꿨을 수 있다.
    // 합쳐 시작했으면 표시가 든 상태가 commit되어 있다. agent가 그 뒤에 고친 것만 diff에 나온다.
    private fun createAgentGit(task: Task, head: String?, base: String) {
        val clone: Path = clones.path(task.repository)
        val worktree: Path = worktreePath(task)
        val merge: Merge? = findMerge(task)
        val directory: Path = Files.createDirectories(agentGitPath(task))
        val branch = "refs/heads/${task.branchName}"
        val inWorktree: Array<String> = arrayOf("--git-dir=$directory", "--work-tree=$worktree")
        git.run(worktree, *inWorktree, "init", "--quiet")
        // init이 적는 이 컴퓨터의 경로는 container 안에 없다. 지우면 .git이 있는 폴더를 작업 공간으로 본다.
        git.run(worktree, *inWorktree, "config", "--unset", "core.worktree")
        git.run(worktree, *inWorktree, "config", "core.autocrlf", "false")
        fun fetch(ref: String, target: String): String =
            git.run(worktree, *inWorktree, "fetch", "--quiet", "--no-recurse-submodules", "--depth=1", clone.toUri().toString(), "$ref:$target")
        fun fetchCommit(commit: String, target: String) {
            val shared = "refs/ade/bases/${task.id.value}"
            git.run(clone, "update-ref", shared, commit)
            fetch(shared, "refs/heads/$target")
            git.run(clone, "update-ref", "-d", shared)
        }
        fetch(if (merge == null) branch else mergeRef(task), branch)
        // PR이 바꾼 것을 볼 수 있게, 갈라져 나온 commit도 하나 넣는다.
        if (merge != null) {
            fetchCommit(merge.base, PULL_REQUEST_BASE)
            fetchCommit(merge.head, PULL_REQUEST_HEAD)
        } else if (head != null) {
            fetchCommit(git.run(clone, "merge-base", base, head).trim(), PULL_REQUEST_BASE)
        }
        git.run(worktree, *inWorktree, "symbolic-ref", "HEAD", branch)
        // 파일은 그대로 두고 index만 채운다.
        git.run(worktree, *inWorktree, "reset", "--quiet", "--mixed")
    }

    override fun cleanUp() {
        clones.cleanUp()
    }

    // agent가 worktree의 .git을 바꿨을 수 있어 그 안에서 git을 실행하지 않는다. 폴더를 지우고 clone 쪽의 기록을 정리한다.
    override fun remove(task: Task) {
        // symbolic link는 따라가지 않고 link만 지운다.
        FileSystemUtils.deleteRecursively(worktreePath(task))
        clones.locking(task.repository) { if (Files.exists(clones.path(task.repository))) removeRecord(task) }
        // 마지막에 지운다. 도중에 서버가 멈춰도 덜 지운 것을 알 수 있다(findAll).
        FileSystemUtils.deleteRecursively(agentGitPath(task))
    }

    // clone 쪽의 기록은 같은 작업을 다시 준비할 때 정리한다(prepare).
    override fun removeAll() = listOf("tasks", "git").forEach { FileSystemUtils.deleteRecursively(root.resolve(it)) }

    override fun freeSpace(): DataSize {
        // 첫 작업을 하기 전에는 아직 없다.
        val existing: Path = generateSequence(root.toAbsolutePath()) { it.parent }.first { Files.exists(it) }
        return DataSize.ofBytes(Files.getFileStore(existing).usableSpace)
    }

    private fun removeRecord(task: Task) {
        val clone: Path = clones.path(task.repository)
        // git이 worktree를 만들다 죽었으면 남는다. 두면 prune이 이 기록을 건너뛴다.
        Files.deleteIfExists(gitDirectory(task).resolve("locked"))
        git.run(clone, "worktree", "prune")
        git.run(clone, "update-ref", "-d", mergeRef(task))
        if (task.kind == TaskKind.REVIEW) git.run(clone, "update-ref", "-d", clones.pullRequestRef(task.issueNumber))
        if (git.run(clone, "branch", "--list", task.branchName).isNotBlank()) {
            git.run(clone, "branch", "-D", task.branchName)
        }
    }

    private fun gitDirectory(task: Task): Path = clones.path(task.repository).resolve(".git/worktrees").resolve(task.id.value)

    private fun agentGitPath(task: Task): Path = root.resolve("git").resolve(task.id.value)

    private fun worktreePath(task: Task): Path = root.resolve("tasks").resolve(task.id.value)

    companion object {
        // GitHub는 100MB가 넘는 파일을 받지 않는다. diff를 memory에 올려 살피므로 바뀐 내용 전체도 그만큼으로 막는다.
        private const val MAX_CHANGE_BYTES = 100 * 1024 * 1024
        private const val TOO_BIG = "바뀐 내용이 너무 큽니다(${MAX_CHANGE_BYTES shr 20}MB 넘음). 빌드 결과나 dump가 들었는지 확인해 주세요."

        private const val BINARY = "바이너리이거나 UTF-8이 아닌 파일이 바뀌었습니다."
        private val PLAIN_MODES: Set<String> = setOf("000000", "100644", "100755")
        private val CREDENTIAL_FILE = Regex(
            """\.env(\.(?!example$|sample$|template$).*)?|.*\.(pem|key|p12|pfx|jks|keystore)|id_(rsa|dsa|ecdsa|ed25519)|\.npmrc|\.netrc|\.pypirc|credentials(\.(json|ya?ml|properties|ini|txt))?|.*secrets?\.(json|ya?ml|properties)|ade-local\.yml""",
            RegexOption.IGNORE_CASE,
        )

        // 실패한 검증이 남긴 것을 치우는 횟수. 보통 한 번이면 된다.
        private const val MAX_DISCARDS = 20

        // 여는 표시와 가운데 줄. 7은 git의 기본 길이다. 한쪽이 파일의 이름을 바꿨으면 그쪽의 경로가 붙는다.
        private val OPENING_MARKERS: List<Regex> = listOf(Regex("<{7,} HEAD(:.*)?"), Regex("={7}"))

        private const val MOVED = "PR에 다른 커밋이 더해져 고치지 않았습니다."

        private const val NO_BRANCH = "couldn't find remote ref"

        // 예: ! [rejected] 1a2b3c -> ade/task-… (stale info)
        private val STALE = Regex("""\[rejected] .* \(stale info\)""")

        // 예: ! [remote rejected] 1a2b3c -> ade/task-… (pre-receive hook declined)
        private val REMOTE_REJECTED = Regex("""\[remote rejected] .* \((.+)\)""")

        // 내용과 상관없이 원격 저장소가 branch를 바꾸지 못했다. 나중에 다시 push하면 될 수 있다.
        // 같은 lock도 원격의 git 버전에 따라 다르게 적힌다(2.43은 "failed to update ref", 2.56은 "reference already exists").
        val REMOTE_FAILURE = Regex(
            "failed to update ref|cannot lock ref|failed to lock|transaction failed to start|reference already exists|" +
                "reference does not exist|incorrect old value provided|internal server error",
            RegexOption.IGNORE_CASE,
        )

        // GitHub의 화면이나 API로 만든 커밋의 committer.
        private const val GITHUB_EMAIL = "noreply@github.com"

        // 푸시하지 않고 이 컴퓨터에서만 쓰는 커밋의 작성자.
        private val LOCAL_AUTHOR: Array<String> = CommitAuthor.UNLINKED.toGitOptions()
    }
}
