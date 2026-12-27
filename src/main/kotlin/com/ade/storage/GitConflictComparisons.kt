package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ComparedLine
import com.ade.domain.ComparedText
import com.ade.domain.ComparisonFailedException
import com.ade.domain.ConflictComparisons
import com.ade.domain.ConflictKind
import com.ade.domain.ConflictedFile
import com.ade.domain.ConflictedRegion
import com.ade.domain.FileChange
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.HiddenReason
import com.ade.domain.LandedCommit
import com.ade.domain.Limited
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskPreparationException
import com.ade.domain.UnmergedFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils

// clone(GitClones) 안에서 git merge-tree로 합쳐 본다. 작업 공간도 branch도 바꾸지 않고, 저장소의 코드나 hook을 실행하지 않는다.
// 경로는 git의 인자로 넘기지 않는다(GitRepositorySnapshots와 같은 까닭이다). 내용은 git이 알려 준 id로 읽는다.
@Component
@ConditionalOnWorker
class GitConflictComparisons(
    private val clones: GitClones,
    private val credentials: ResourceCredentials,
) : ConflictComparisons {
    private val git: CommandLine = clones.git

    override fun readCommits(task: Task): ComparedCommits = clones.locking(task.repository) {
        if (!Files.exists(clones.path(task.repository))) fetch(task, task.baseBranch)
        val refs: List<String> = listOf(task.baseBranch, task.branchName).map { "refs/heads/$it" }
        val output: String = try {
            clones.runRemote(task.repository, "ls-remote", "origin", *refs.toTypedArray())
        } catch (e: IllegalStateException) {
            if (e is CommandTimeoutException || clones.isOutage(e)) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            throw ComparisonFailedException("GitHub에서 두 branch를 읽지 못했습니다. 저장소를 볼 권한이 바뀌었을 수 있습니다.", e)
        }
        // "<commit> TAB <ref>"
        val commits: Map<String, String> = output.lines().filter { '\t' in it }.associate { it.substringAfter('\t') to it.substringBefore('\t') }
        ComparedCommits(commits[refs[0]] ?: throw missing("기준", task.baseBranch), commits[refs[1]] ?: throw missing("PR의", task.branchName))
    }

    private fun missing(label: String, branch: String) = ComparisonFailedException("GitHub에 $label branch($branch)가 없습니다.")

    override fun compare(task: Task, commits: ComparedCommits): ComparedChanges {
        val clone: Path = clones.path(task.repository)
        fetchMissing(task, clone, commits)
        if (!clones.canMergeTrees()) throw ComparisonFailedException("ADE 서버의 git이 2.40보다 낮습니다.")
        val ancestor: String = git.runBounded(clone, "merge-base", commits.base, commits.head, maxBytes = MAX_LIST_BYTES, successCodes = setOf(0, 1)).text.trim()
            .ifEmpty { throw ComparisonFailedException("두 branch에 공통 조상이 없습니다.") }
        val merge: MergedTree = merge(clone, commits)
        val temp: Path = Files.createTempDirectory("ade-compare")
        try {
            return Comparison(clone, temp, commits, ancestor, merge).read()
        } finally {
            FileSystemUtils.deleteRecursively(temp)
        }
    }

    private fun fetch(task: Task, branch: String) {
        try {
            clones.fetch(task.repository, branch, label = "branch")
        } catch (e: TaskPreparationException) {
            if (e.cause is CommandTimeoutException) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            throw ComparisonFailedException(e.reason, e)
        }
    }

    private fun fetchMissing(task: Task, clone: Path, commits: ComparedCommits) {
        fun isMissing(): Boolean = git.run(clone, "cat-file", "--batch-check", input = "${commits.base}^{commit}\n${commits.head}^{commit}\n").lines().any { it.endsWith(" missing") }
        if (!isMissing()) return
        listOf(task.baseBranch, task.branchName).forEach { fetch(task, it) }
        // 읽은 뒤 받는 사이에 force push했다. 다음에 새 commit으로 견준다.
        if (isMissing()) throw ComparisonFailedException("견주는 사이에 commit이 바뀌었습니다.")
    }

    // 합쳐 본 tree와, 부딪힌 파일마다의 세 가지 내용.
    private class MergedTree(val tree: String, val files: Map<String, Map<Int, Stage>>, val messages: List<Message>)

    private class Stage(val mode: String, val blob: String)

    private class Message(val paths: List<String>, val type: String, val text: String)

    private fun merge(clone: Path, commits: ComparedCommits): MergedTree {
        val output: CommandOutput = git.runBounded(
            clone, "merge-tree", "--write-tree", "-z", "--messages", commits.base, commits.head, maxBytes = MAX_LIST_BYTES, successCodes = setOf(0, CONFLICTED),
        )
        if (output.cut) throw ComparisonFailedException("부딪힌 파일이 너무 많아 견주지 않았습니다.")
        check(output.text.isNotBlank()) { output.errors }
        // "tree NUL", "<mode> <id> <단계> TAB 경로 NUL"이 이어지고, 빈 것 하나 뒤에 "경로의 수 NUL 경로 NUL ... 종류 NUL 글 NUL"이 이어진다.
        val fields: List<String> = output.text.split('\u0000')
        val entries: List<String> = fields.drop(1).takeWhile { it.isNotEmpty() }
        val files: MutableMap<String, MutableMap<Int, Stage>> = linkedMapOf()
        entries.forEach { entry ->
            val (mode: String, blob: String, stage: String) = entry.substringBefore('\t').split(' ')
            files.getOrPut(entry.substringAfter('\t')) { mutableMapOf() }[stage.toInt()] = Stage(mode, blob)
        }
        val messages: MutableList<Message> = mutableListOf()
        val rest: Iterator<String> = fields.drop(entries.size + 2).iterator()
        while (rest.hasNext()) {
            val count: Int = rest.next().toIntOrNull() ?: break
            messages += Message(List(count) { rest.next() }, rest.next(), rest.next().trim())
        }
        return MergedTree(fields.first(), files, messages)
    }

    // 비교 하나. 저장할 글의 양을 함께 센다.
    private inner class Comparison(
        private val clone: Path,
        private val temp: Path,
        private val commits: ComparedCommits,
        private val ancestor: String,
        private val merge: MergedTree,
    ) {
        private var budget: Int = MAX_TOTAL_CHARS

        fun read(): ComparedChanges {
            val paths: List<String> = merge.files.keys.toList()
            val conflicts: List<ConflictedFile> = paths.take(MAX_CONFLICTS).map { readConflict(it, merge.files.getValue(it)) }
            // 이름이 없는 충돌은 여기까지 오지 않으면 충돌이 없는 것으로 보인다. 예: 폴더의 이름이 바뀌었다.
            val unnamed: List<Message> = if (paths.isEmpty()) merge.messages.filter { it.type.startsWith("CONFLICT") } else emptyList()
            val (conflicted: List<RawChange>, unmerged: List<RawChange>) = readRawChanges().partition { it.path in merge.files || it.previousPath in merge.files }
            val others: List<UnmergedFile> = unmerged.take(MAX_OTHERS).mapIndexed { index, change -> readOther(change, withPatch = index < MAX_PATCHES) }
            val landed: Limited<LandedCommit> = readLanded(paths.take(MAX_CONFLICTS).toSet())
            return ComparedChanges(
                ancestor,
                conflicts + unnamed.map { ConflictedFile(it.paths.firstOrNull().orEmpty(), ConflictKind.OTHER, emptyList(), 0, patch = null, contained = false, HiddenReason.UNSPLIT, it.text) },
                omittedConflicts = maxOf(paths.size - MAX_CONFLICTS, 0),
                others, omittedOthers = unmerged.size - others.size,
                landed.items, moreLanded = landed.cut,
                // 부딪힌 파일의 이름이나 실행 권한을 바꾼 것도 PR만의 변경이다.
                contained = paths.size <= MAX_CONFLICTS && unnamed.isEmpty() && conflicts.all { it.contained } && unmerged.isEmpty() && conflicted.all { it.keepsPlace },
            )
        }

        private fun readConflict(path: String, stages: Map<Int, Stage>): ConflictedFile {
            val kind: ConflictKind = when (stages.keys) {
                setOf(1, 2, 3) -> ConflictKind.BOTH_CHANGED
                setOf(2, 3) -> ConflictKind.BOTH_ADDED
                setOf(1, 2) -> ConflictKind.DELETED_IN_PULL_REQUEST
                setOf(1, 3) -> ConflictKind.DELETED_IN_BASE
                else -> ConflictKind.OTHER
            }
            val detail: String? = if (kind == ConflictKind.OTHER) merge.messages.filter { path in it.paths && it.type.startsWith("CONFLICT") }.joinToString("\n") { it.text }.ifEmpty { null } else null
            fun hidden(reason: HiddenReason) = ConflictedFile(path, kind, emptyList(), 0, patch = null, contained = false, reason, detail)
            if (kind == ConflictKind.OTHER) return hidden(HiddenReason.UNSPLIT)
            hiddenReason(stages.values)?.let { return hidden(it) }
            val files: Map<Int, String> = (1..3).associateWith { stages[it]?.let { stage -> unpack(stage.blob) } ?: EMPTY.also { name -> Files.write(temp.resolve(name), ByteArray(0)) } }
            if (files.values.any { isBinary(temp.resolve(it)) }) return hidden(HiddenReason.BINARY)
            val (old: String, base: String, head: String) = listOf(1, 2, 3).map { files.getValue(it) }
            return when (kind) {
                ConflictKind.DELETED_IN_PULL_REQUEST -> ConflictedFile(path, kind, emptyList(), 0, clip(diff(old, base)), contained = false)
                ConflictKind.DELETED_IN_BASE -> ConflictedFile(path, kind, emptyList(), 0, clip(diff(old, head)), contained = false)
                else -> {
                    val regions: List<Region> = parse(mergeFile("--diff3", base, old, head))
                    // merge-tree와 merge-file은 줄을 맞추는 방법이 달라 드물게 어긋난다.
                    if (regions.isEmpty()) return ConflictedFile(path, kind, emptyList(), 0, clip(diff(old, head)), contained = false, HiddenReason.UNSPLIT)
                    // 부딪힌 곳은 기준 branch의 것으로 두고 합치면, 기준 branch와 다른 것이 PR만의 변경이다.
                    val kept: String = "$base.kept".also { Files.writeString(temp.resolve(it), mergeFile("--ours", base, old, head)) }
                    val patch: List<String> = diff(base, kept)
                    val shown: List<ConflictedRegion> = regions.map { region ->
                        ConflictedRegion.of(region.base, region.ancestor, region.head) { ComparedText(it) }
                    }
                    ConflictedFile(
                        path, kind, shown.take(MAX_REGIONS).map { clip(it) }, maxOf(shown.size - MAX_REGIONS, 0), patch.ifEmpty { null }?.let { clip(it) },
                        contained = patch.isEmpty() && shown.all { it.contained },
                    )
                }
            }
        }

        private fun hiddenReason(stages: Collection<Stage>): HiddenReason? = when {
            stages.any { it.mode == SUBMODULE } -> HiddenReason.SUBMODULE
            budget <= 0 -> HiddenReason.OMITTED
            stages.any { sizeOf(it.blob) > MAX_FILE_BYTES } -> HiddenReason.TOO_BIG
            else -> null
        }

        private fun sizeOf(blob: String): Long = git.run(clone, "cat-file", "-s", blob).trim().toLong()

        // 내용을 byte 그대로 임시 파일로 꺼내고 그 이름을 돌려준다. UTF-8이 아닌 글도 git이 그대로 견준다.
        private fun unpack(blob: String): String = git.run(temp, "--git-dir=${gitDirectory()}", "unpack-file", blob).trim()

        private fun gitDirectory(): Path = clone.resolve(".git")

        // git이 binary인지 정하는 방법과 같다.
        private fun isBinary(file: Path): Boolean = Files.newInputStream(file).use { it.readNBytes(BINARY_CHECK_BYTES) }.any { it == 0.toByte() }

        // 표시를 길게 해 파일에 원래 있던 표시와 섞이지 않게 한다. 충돌한 수만큼을 exit code로 돌려준다.
        private fun mergeFile(option: String, base: String, old: String, head: String): String {
            val output: CommandOutput = git.runBounded(
                temp, "--git-dir=${gitDirectory()}", "merge-file", "-p", option, "--marker-size=$MARKER_SIZE", "-L", BASE, "-L", ANCESTOR, "-L", HEAD, base, old, head,
                maxBytes = MAX_LIST_BYTES, successCodes = (0..127).toSet(),
            )
            check(!output.cut) { "git merge-file: 출력이 너무 크다" }
            return output.text
        }

        private fun diff(old: String, new: String): List<String> {
            val output: CommandOutput = git.runBounded(
                temp, "--git-dir=${gitDirectory()}", "diff", "--no-index", "--no-color", "--no-ext-diff", "--no-textconv", "--", old, new, maxBytes = MAX_LIST_BYTES, successCodes = setOf(0, 1),
            )
            // 앞의 몇 줄에는 임시 파일의 이름이 있다.
            return output.text.removeSuffix("\n").lines().dropWhile { !it.startsWith("@@") }
        }

        // 합쳐 보면 기준 branch와 달라지는 파일. 부딪힌 것도 든다.
        private fun readRawChanges(): List<RawChange> {
            val output: CommandOutput = git.runBounded(clone, "diff-tree", "-r", "-M", "--raw", "-z", "--no-abbrev", commits.base, merge.tree, maxBytes = MAX_LIST_BYTES)
            if (output.cut) throw ComparisonFailedException("PR이 바꾼 파일이 너무 많아 견주지 않았습니다.")
            // ":<전 mode> <뒤 mode> <전 id> <뒤 id> <종류> NUL 경로 NUL". 이름을 바꿨으면 경로가 둘이다.
            val rest: Iterator<String> = output.text.split('\u0000').iterator()
            val changes: MutableList<RawChange> = mutableListOf()
            while (rest.hasNext()) {
                val record: String = rest.next()
                if (!record.startsWith(":")) break
                val (oldMode: String, newMode: String, oldBlob: String, newBlob: String, status: String) = record.drop(1).split(' ')
                val first: String = rest.next()
                val renamed: String? = if (status.startsWith("R")) rest.next() else null
                changes += RawChange(renamed ?: first, first.takeIf { renamed != null }, changeOf(status), listOf(Stage(oldMode, oldBlob), Stage(newMode, newBlob)))
            }
            return changes
        }

        private fun changeOf(status: String): FileChange = when (status.first()) {
            'A' -> FileChange.ADDED
            'D' -> FileChange.DELETED
            'R' -> FileChange.RENAMED
            else -> FileChange.MODIFIED
        }

        private fun readOther(change: RawChange, withPatch: Boolean): UnmergedFile {
            val present: List<Stage> = change.stages.filter { it.mode != ABSENT }
            val hidden: HiddenReason? = if (withPatch) hiddenReason(present) else HiddenReason.OMITTED
            if (hidden != null) return UnmergedFile(change.path, change.previousPath, change.change, patch = null, hidden)
            val (old: String, new: String) = change.stages.map { if (it.mode == ABSENT) EMPTY.also { name -> Files.write(temp.resolve(name), ByteArray(0)) } else unpack(it.blob) }
            if (listOf(old, new).any { isBinary(temp.resolve(it)) }) return UnmergedFile(change.path, change.previousPath, change.change, patch = null, HiddenReason.BINARY)
            return UnmergedFile(change.path, change.previousPath, change.change, diff(old, new).ifEmpty { null }?.let { clip(it) })
        }

        // PR에 없는 기준 branch의 commit 가운데 그 파일을 바꾼 것. 병합 commit은 병합한 PR 하나로 본다(--first-parent).
        // git에 경로를 주지 않고 모두 읽어 고른다. 경로를 주면 git이 바로 병합한 것을 빼놓기도 한다.
        private fun readLanded(paths: Set<String>): Limited<LandedCommit> {
            if (paths.isEmpty()) return Limited(emptyList(), cut = false)
            val output: CommandOutput = git.runBounded(
                clone, "log", "--first-parent", "--diff-merges=first-parent", "--no-renames", "--name-only", "-z", "-n", "$MAX_HISTORY", "--format=%x01%H%n%cI%n%s%n%b%x02", "${commits.head}..${commits.base}",
                maxBytes = MAX_LIST_BYTES,
            )
            val records: List<String> = output.text.split('\u0001').drop(1).let { if (output.cut) it.dropLast(1) else it }
            val landed: List<LandedCommit> = records.mapNotNull { record ->
                val changed: List<String> = record.substringAfterLast('\u0002').split('\u0000').map { it.removePrefix("\n") }.filter { it in paths }
                if (changed.isEmpty()) null else landed(record.substringBeforeLast('\u0002').lines(), changed)
            }
            return Limited(landed.take(MAX_LANDED), cut = output.cut || records.size == MAX_HISTORY || landed.size > MAX_LANDED)
        }

        private fun landed(lines: List<String>, paths: List<String>): LandedCommit {
            val merged: Int? = MERGE_TITLE.find(lines[2])?.groupValues?.get(1)?.toInt()
            // GitHub의 병합 commit은 본문의 첫 줄에 PR의 제목이 있다.
            val title: String = lines.drop(3).firstOrNull { it.isNotBlank() }?.takeIf { merged != null } ?: lines[2]
            return LandedCommit(lines[0], clipLine(title), merged ?: SQUASH_TITLE.find(lines[2])?.groupValues?.get(1)?.toInt(), OffsetDateTime.parse(lines[1]).toInstant(), paths)
        }

        private fun clip(region: ConflictedRegion): ConflictedRegion = with(region) { ConflictedRegion(clip(base), clip(ancestor), clip(head), baseOnly, headOnly, contained) }

        private fun clip(patch: List<String>): ComparedText = clip(ComparedText(patch.map { ComparedLine(it, it.startsWith("+") || it.startsWith("-")) }))

        private fun clip(text: ComparedText): ComparedText {
            val lines: MutableList<ComparedLine> = mutableListOf()
            for (line: ComparedLine in text.lines.take(MAX_LINES)) {
                if (budget <= 0) break
                val clipped = ComparedLine(clipLine(line.text), line.only)
                budget -= clipped.text.length + 1
                lines += clipped
            }
            return ComparedText(lines, omittedLines = text.lines.size - lines.size)
        }
    }

    // agent가 commit한 것은 push하기 전에 확인하지만(GitWorkspaceManager.push) 사람이 넣은 것은 보지 않는다. NUL은 JSON column에는 들어가도 화면에 낼 수 없다.
    private fun clipLine(line: String): String {
        val text: String = credentials.mask(line).removeSuffix("\r").replace("\u0000", "")
        return if (text.length <= MAX_LINE_CHARS) text else text.substring(0, text.offsetByCodePoints(0, text.codePointCount(0, MAX_LINE_CHARS))) + "…"
    }

    private class RawChange(val path: String, val previousPath: String?, val change: FileChange, val stages: List<Stage>) {
        val keepsPlace: Boolean get() = change == FileChange.MODIFIED && stages[0].mode == stages[1].mode
    }

    private class Region(val base: List<String>, val ancestor: List<String>, val head: List<String>)

    // git merge-file --diff3가 넣은 표시로 부딪힌 구간을 나눈다.
    private fun parse(merged: String): List<Region> {
        val regions: MutableList<Region> = mutableListOf()
        val sides: List<MutableList<String>> = List(3) { mutableListOf() }
        // 0은 기준 branch, 1은 공통 조상, 2는 PR이다. 구간 밖이면 null이다.
        var side: Int? = null
        merged.removeSuffix("\n").split('\n').forEach { line ->
            when {
                side == null && line.startsWith(OPENING) -> side = 0
                side == 0 && line.startsWith(MIDDLE) -> side = 1
                side == 1 && line.trimEnd('\r') == SEPARATOR -> side = 2
                side == 2 && line.startsWith(CLOSING) -> {
                    regions += Region(sides[0].toList(), sides[1].toList(), sides[2].toList())
                    sides.forEach { it.clear() }
                    side = null
                }
                side != null -> sides[checkNotNull(side)] += line
            }
        }
        return regions
    }

    companion object {
        // git merge-tree가 충돌했을 때의 exit code.
        private const val CONFLICTED = 1
        private const val SUBMODULE = "160000"
        private const val ABSENT = "000000"
        private const val EMPTY = "empty"

        private const val MAX_LIST_BYTES = 4 * 1024 * 1024
        private const val MAX_FILE_BYTES = 1024 * 1024
        private const val BINARY_CHECK_BYTES = 8000

        // 화면 하나에 보일 양이다. 더 있으면 GitHub에서 본다.
        private const val MAX_CONFLICTS = 20
        private const val MAX_REGIONS = 20
        private const val MAX_OTHERS = 100
        private const val MAX_PATCHES = 20
        private const val MAX_LANDED = 20
        private const val MAX_HISTORY = 1000
        private const val MAX_LINES = 120
        private const val MAX_LINE_CHARS = 500
        private const val MAX_TOTAL_CHARS = 200_000

        private const val MARKER_SIZE = 60
        private const val BASE = "ade-base"
        private const val ANCESTOR = "ade-ancestor"
        private const val HEAD = "ade-head"
        private val OPENING: String = "${"<".repeat(MARKER_SIZE)} $BASE"
        private val MIDDLE: String = "${"|".repeat(MARKER_SIZE)} $ANCESTOR"
        private val SEPARATOR: String = "=".repeat(MARKER_SIZE)
        private val CLOSING: String = "${">".repeat(MARKER_SIZE)} $HEAD"

        // GitHub가 병합하며 만드는 제목. 하나로 합쳤으면(squash) 뒤에 번호가 붙는다.
        private val MERGE_TITLE = Regex("^Merge pull request #(\\d{1,9}) from ")
        private val SQUASH_TITLE = Regex("\\(#(\\d{1,9})\\)$")
    }
}
