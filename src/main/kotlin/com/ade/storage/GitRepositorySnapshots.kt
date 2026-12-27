package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.EntryType
import com.ade.domain.Limited
import com.ade.domain.LineMatch
import com.ade.domain.RepositoryEntry
import com.ade.domain.RepositorySnapshot
import com.ade.domain.RepositorySnapshots
import com.ade.domain.SearchTimeoutException
import com.ade.domain.TargetRepository
import com.ade.domain.pathProblem
import java.time.Duration
import org.springframework.stereotype.Component

// clone(GitClones)에 있는 commit을 git으로 읽는다. 있는 commit은 바뀌지 않으므로 clone의 lock을 잡지 않는다.
// 경로와 찾을 글자는 git의 인자로 넘기지 않는다. "-"로 시작하는 이름이나 ":(glob)"에 다른 뜻이 생기고, 서버의 locale에 따라 한글이 깨진다.
@Component
@ConditionalOnWorker
class GitRepositorySnapshots(
    private val clones: GitClones,
) : RepositorySnapshots {
    // GitHub에 연결하지 않으므로 token을 넣지 않는다. 오류 출력을 읽으므로 번역하지 않게 한다.
    private val git = CommandLine("git", Duration.ofMinutes(1), mapOf("LC_ALL" to "C"))

    override fun take(repository: TargetRepository): RepositorySnapshot = clones.locking(repository.ref) {
        val base: String = clones.fetch(repository.ref, repository.baseBranch)
        RepositorySnapshot(repository.ref, git.run(clones.path(repository.ref), "rev-parse", "--verify", "$base^{commit}").trim())
    }

    override fun find(snapshot: RepositorySnapshot, path: String): RepositoryEntry? = findObject(snapshot, path)?.entry

    override fun list(snapshot: RepositorySnapshot, directory: String, recursive: Boolean): Limited<RepositoryEntry> {
        val objects: Limited<GitObject> = listTree(snapshot, requireTree(snapshot, directory), directory, recursive)
        return Limited(objects.items.map { it.entry }, objects.cut)
    }

    override fun read(snapshot: RepositorySnapshot, path: String): String {
        val file: GitObject? = findObject(snapshot, path)
        require(file?.entry?.type == EntryType.FILE) { "읽을 수 있는 파일이 아니다" }
        return git.run(clones.path(snapshot.repository), "cat-file", "blob", file.id)
    }

    override fun search(snapshot: RepositorySnapshot, directory: String, text: String, limit: Int): Limited<LineMatch> {
        val tree: String = requireTree(snapshot, directory)
        // 이 컴퓨터의 설정이 색이나 열 번호를 넣거나 submodule 안까지 보게 하지 않는다. 1로 끝나면 찾은 것이 없는 것이다.
        val output: CommandOutput = try {
            git.runBounded(
                clones.path(snapshot.repository),
                "grep", "--no-color", "--no-column", "--no-recurse-submodules", "--full-name", "-F", "-I", "-n", "-z", "-f", "-", tree,
                input = "$text\n", maxBytes = MAX_SEARCH_BYTES, successCodes = setOf(0, 1),
            )
        } catch (e: CommandTimeoutException) {
            throw SearchTimeoutException(e)
        }
        // git grep은 읽지 못한 파일이 있어도 건너뛰고 정상으로 끝난다.
        check(output.errors.lines().none { it.startsWith("error: ") }) { "git grep: ${output.errors}" }
        val matches: List<LineMatch> = matches(output.text, tree, directory).take(limit + 1).toList()
        return Limited(matches.take(limit), cut = output.cut || matches.size > limit)
    }

    // "<tree>:경로 NUL 줄 번호 NUL 내용 줄바꿈"이 이어진다. 경로에는 줄바꿈이 들 수 있어 차례대로 자른다.
    private fun matches(output: String, tree: String, directory: String): Sequence<LineMatch> = sequence {
        var start = 0
        while (start < output.length) {
            val pathEnd: Int = output.indexOf('\u0000', start)
            val lineEnd: Int = if (pathEnd < 0) -1 else output.indexOf('\u0000', pathEnd + 1)
            // 상한에서 잘린 마지막 결과다.
            if (lineEnd < 0) return@sequence
            val textEnd: Int = output.indexOf('\n', lineEnd).let { if (it < 0) output.length else it }
            val path: String = output.substring(start + tree.length + 1, pathEnd)
            yield(LineMatch(join(directory, path), output.substring(pathEnd + 1, lineEnd).toInt(), output.substring(lineEnd + 1, textEnd).removeSuffix("\r")))
            start = textEnd + 1
        }
    }

    private class GitObject(val id: String, val entry: RepositoryEntry)

    // 상위 폴더의 목록에서 이름이 똑같은 것을 고른다.
    private fun findObject(snapshot: RepositorySnapshot, path: String): GitObject? {
        if (pathProblem(path) != null) return null
        val parent: String = path.substringBeforeLast('/', missingDelimiterValue = "")
        val tree: String = findTree(snapshot, parent) ?: return null
        return listTree(snapshot, tree, parent, recursive = false).items.find { it.entry.path == path }
    }

    // 폴더의 git object id. 폴더가 아니면 null이다. git은 폴더의 내용만 따라가므로 symbolic link나 submodule의 아래는 없는 것으로 나온다.
    private fun findTree(snapshot: RepositorySnapshot, directory: String): String? {
        if (directory.isNotEmpty() && pathProblem(directory) != null) return null
        val output: String = git.run(clones.path(snapshot.repository), "cat-file", "--batch-check", input = "${snapshot.commit}:$directory\n")
        // "<id> tree <크기>" 또는 "<넣은 이름> missing"
        return TREE.matchEntire(output.trim())?.groupValues?.get(1)
    }

    private fun requireTree(snapshot: RepositorySnapshot, directory: String): String =
        requireNotNull(findTree(snapshot, directory)) { "폴더가 아니다" }

    private fun listTree(snapshot: RepositorySnapshot, tree: String, directory: String, recursive: Boolean): Limited<GitObject> {
        val options: Array<String> = if (recursive) arrayOf("-r", "-l", "-z") else arrayOf("-l", "-z")
        val output: CommandOutput = git.runBounded(clones.path(snapshot.repository), "ls-tree", *options, tree, maxBytes = MAX_LIST_BYTES)
        // "<mode> <종류> <id> <크기> TAB 경로 NUL"이 이어진다. 마지막 NUL의 뒤는 비었거나 상한에서 잘린 것이다.
        val objects: List<GitObject> = output.text.split('\u0000').dropLast(1).map { record ->
            val (mode: String, _, id: String, size: String) = record.substringBefore('\t').split(SPACES)
            val type: EntryType = when (mode) {
                "040000" -> EntryType.DIRECTORY
                "120000" -> EntryType.SYMBOLIC_LINK
                "160000" -> EntryType.SUBMODULE
                else -> EntryType.FILE
            }
            GitObject(id, RepositoryEntry(join(directory, record.substringAfter('\t')), type, size = if (type == EntryType.FILE) size.toLong() else 0))
        }
        return Limited(objects, output.cut)
    }

    private fun join(directory: String, path: String): String = if (directory.isEmpty()) path else "$directory/$path"

    companion object {
        private const val MAX_LIST_BYTES = 20 * 1024 * 1024
        private const val MAX_SEARCH_BYTES = 4 * 1024 * 1024

        private val TREE = Regex("([0-9a-f]+) tree \\d+")
        private val SPACES = Regex(" +")
    }
}
