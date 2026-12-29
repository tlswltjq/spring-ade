package com.ade.api.ui

import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ComparedText
import com.ade.domain.ConflictComparison
import com.ade.domain.ConflictDetail
import com.ade.domain.ConflictKind
import com.ade.domain.ConflictSide
import com.ade.domain.ConflictedFile
import com.ade.domain.ConflictedRegion
import com.ade.domain.FileChange
import com.ade.domain.FixCause
import com.ade.domain.FixResult
import com.ade.domain.GitHubSite
import com.ade.domain.HiddenReason
import com.ade.domain.LandedCommit
import com.ade.domain.MergedWork
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskFix
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import com.ade.domain.UnmergedFile
import java.time.Duration

// 충돌한 PR에서 무엇을 정할지와, 정하는 데 필요한 양쪽의 내용. 화면은 여기의 글을 그대로 쓴다.
class ConflictPage(
    val id: String,
    // 이 화면이나 작업 상세를 연 목록.
    val back: ReturnLink,
    // 돌아갈 목록을 함께 적은 작업 상세의 주소.
    val taskHref: String,
    val repo: String,
    val repoHref: String,
    val issue: Int,
    val issueHref: String,
    val title: String?,
    val scope: String?,
    val base: String,
    val pullRequest: ConflictLink?,
    val heading: String,
    // 칸의 색. Badge와 같다.
    val tone: String,
    // 확인한 사실.
    val facts: List<String>,
    // 근거가 있을 때만 있다.
    val recommendation: String?,
    // 답할 질문이 작업 상세에 있다.
    val asked: Boolean,
    val choices: List<ConflictChoice>,
    // 견준 것이 없으면 아래는 모두 비어 있고, 까닭은 facts에 있다.
    val files: List<ConflictFileView>,
    val omittedFiles: Int,
    val others: List<UnmergedFileView>,
    val omittedOthers: Int,
    val landed: List<LandedView>,
    val moreLanded: Boolean,
    // 같은 이슈로 ADE가 연 PR 가운데 병합된 것.
    val merged: List<MergedView>,
    val compared: ComparedView?,
) {
    companion object {
        // 마지막으로 확인한 지 이만큼 지났으면 그사이 기준 branch가 바뀌었을 수 있다고 말한다. worker는 1분마다 본다.
        private val STALE_AFTER: Duration = Duration.ofMinutes(10)
        private const val MAX_LISTED = 8

        // 이 화면의 주소. 열린 PR이 충돌했을 때만 있다. 견준 것이 아직 없어도 왜 없는지를 보여 준다.
        fun hrefOf(task: Task, pullRequest: PullRequest?): String? =
            if (task.kind != TaskKind.REVIEW && pullRequest != null && pullRequest.state == PullRequestState.OPEN && pullRequest.conflicted) "/ui/tasks/${task.id.value}/conflict" else null

        // back과 hasProjects는 TaskDetailPage.of와 같다.
        fun of(detail: ConflictDetail, site: GitHubSite, times: Times, back: ReturnLink?, hasProjects: Boolean): ConflictPage {
            val task: Task = detail.task
            val projectHref: String? = task.projectId?.takeIf { hasProjects }?.let { "/ui/projects/${it.value}" }
            val pullRequest: PullRequest? = detail.pullRequest
            val conflicted: Boolean = hrefOf(task, pullRequest) != null
            // PR의 commit이 바뀌었으면 옛것이다. 기준 branch가 바뀐 것은 worker가 알아채고 새로 견준다.
            val comparison: ConflictComparison? = detail.comparison?.takeIf { conflicted && it.changes != null && it.commits?.head == pullRequest?.headCommit }
            val changes: ComparedChanges? = comparison?.changes
            val stale: Boolean = comparison != null && comparison.checkedAt < times.now - STALE_AFTER
            val working: Boolean = task.status == TaskStatus.QUEUED || task.status == TaskStatus.RUNNING
            val asked: Boolean = task.status == TaskStatus.ASKED
            val decides: Boolean = conflicted && !working && !asked
            val contained: Boolean = changes?.contained == true
            val links = ConflictLinks(task, pullRequest, comparison?.commits, site)
            return ConflictPage(
                id = task.id.value,
                back = back ?: ReturnLink.default(task, projectHref),
                taskHref = back?.detailOf(task.id.value) ?: "/ui/tasks/${task.id.value}",
                repo = task.repo,
                repoHref = projectHref ?: TaskListPage.href(task.repo, null),
                issue = task.issueNumber,
                issueHref = site.issue(task.repo, task.issueNumber),
                title = detail.title,
                scope = task.scope,
                base = task.baseBranch,
                pullRequest = links.pullRequest,
                heading = when {
                    pullRequest == null -> "아직 연 PR이 없습니다"
                    pullRequest.state != PullRequestState.OPEN -> if (pullRequest.state == PullRequestState.MERGED) "PR이 이미 병합됐습니다" else "PR이 이미 닫혔습니다"
                    !conflicted -> "지금은 충돌하지 않습니다"
                    task.status == TaskStatus.RUNNING -> "ADE가 이 PR을 고치고 있습니다"
                    working -> "ADE가 이 PR을 고칠 차례를 기다립니다"
                    asked -> "ADE의 질문에 먼저 답해 주세요"
                    changes == null -> "PR의 충돌을 풀어야 합니다"
                    contained -> "PR을 닫을지 정해 주세요"
                    else -> "충돌을 어떻게 풀지 정해 주세요"
                },
                tone = if (!conflicted) "plain" else if (working) "running" else if (asked) "warning" else "critical",
                facts = if (!conflicted) emptyList() else factsOf(detail, changes, stale, working, times),
                recommendation = if (decides && contained && !stale) "${task.baseBranch} 쪽을 남기고 PR을 닫는 것을 추천합니다. PR의 변경이 이미 모두 있어 잃는 것이 없습니다. 이슈가 요구한 것을 다 채웠는지는 ADE가 확인하지 않았으니 이슈를 보고 닫아 주세요." else null,
                asked = conflicted && asked,
                choices = if (decides) choicesOf(detail, changes, recommended = contained && !stale) else emptyList(),
                files = changes?.conflicts.orEmpty().mapIndexed { index, file -> ConflictFileView.of(index + 1, file, task.baseBranch, links) },
                omittedFiles = changes?.omittedConflicts ?: 0,
                others = changes?.others.orEmpty().mapIndexed { index, file -> UnmergedFileView.of(index + 1, file, links) },
                omittedOthers = changes?.omittedOthers ?: 0,
                landed = changes?.landed.orEmpty().map { LandedView.of(it, task.repo, site, times) },
                moreLanded = changes?.moreLanded == true,
                merged = if (conflicted) detail.merged.map { MergedView.of(it, site, times) } else emptyList(),
                compared = comparison?.let { ComparedView(links.base(it), links.head(it), ConflictLink(short(checkNotNull(it.changes).ancestor), site.commit(task.repo, it.changes.ancestor)), times.moment(it.comparedAt), times.moment(it.checkedAt)) },
            )
        }

        private fun factsOf(detail: ConflictDetail, changes: ComparedChanges?, stale: Boolean, working: Boolean, times: Times): List<String> {
            val base: String = detail.task.baseBranch
            val number: Int = checkNotNull(detail.pullRequest).number
            return listOfNotNull(
                "지금 정할 것은 없습니다. 끝나면 PR의 커밋이 바뀌고 아래의 비교는 새로 만듭니다.".takeIf { working },
                when {
                    changes == null -> "PR(#$number)이 기준 브랜치($base)와 충돌해 병합할 수 없습니다."
                    changes.conflicts.isEmpty() -> "GitHub는 충돌한다고 했지만 ADE가 git으로 합쳐 보니 충돌하는 곳이 없습니다. GitHub가 다시 계산하면 풀릴 수 있습니다."
                    else -> "PR(#$number)과 기준 브랜치($base)가 파일 ${changes.conflicts.size + changes.omittedConflicts}개에서 충돌합니다: ${listed(changes.conflicts.map { it.path }, changes.omittedConflicts)}"
                },
                if (changes == null) whyMissing(detail) else null,
                when {
                    changes == null -> null
                    changes.contained -> "PR이 더하거나 지운 것이 ${base}에 이미 모두 있습니다."
                    else -> (lostOf(changes, base).size + changes.omittedOthers).takeIf { it > 0 }?.let { "PR에만 있는 변경이 파일 ${it}개에 남아 있습니다." }
                },
                changes?.omittedConflicts?.takeIf { it > 0 }?.let { "충돌한 파일 ${it}개는 내용을 비교하지 않았습니다." },
                detail.merged.firstOrNull()?.let { "같은 이슈의 PR(#${it.pullRequest.number})이 먼저 병합됐습니다." },
                attemptOf(detail).takeIf { !working },
                detail.hold?.let { messageOf(it) },
                detail.comparison?.takeIf { stale }?.let { "${times.moment(it.checkedAt).adverb} 마지막으로 확인했습니다. 그 뒤에 ${base}에 새 커밋이 들어왔을 수 있습니다." },
            )
        }

        private fun whyMissing(detail: ConflictDetail): String {
            val known: ConflictComparison? = detail.comparison
            return when {
                known?.commits != null && known.commits.head != detail.pullRequest?.headCommit -> "PR의 커밋이 바뀌어 전에 비교한 것은 쓰지 않습니다. 새로 비교하면 여기에 나옵니다."
                known?.failure != null -> "양쪽을 비교하지 못했습니다. ${known.failure}" + if (known.isGivenUp) " PR이나 기준 브랜치(${detail.task.baseBranch})가 바뀌면 다시 비교합니다." else ""
                detail.hold != null -> "프로젝트가 일을 맡지 않는 동안에는 양쪽을 비교하지 않습니다."
                else -> "아직 양쪽을 비교하지 않았습니다. 충돌을 알아채면 몇 분 안에 비교해 여기에 보여 줍니다."
            }
        }

        // 실제로 맡긴 기록만 말한다. 이슈를 맡은 첫 일은 충돌을 풀어 본 것이 아니다.
        private fun attemptOf(detail: ConflictDetail): String {
            val last: TaskFix? = detail.fixes.lastOrNull { it.cause is FixCause.Conflict || it.cause is FixCause.ReviewRequest }
            val label: String = if (last?.cause is FixCause.Conflict) "충돌 해결" else "댓글로 요청한 작업"
            return when {
                last == null && detail.task.goalId != null -> "아직 충돌 해결을 시도하지 않았습니다. 목표의 PR이라 ADE가 자동으로 해결을 시작합니다. 시작하지 않으면 아래에서 결정해 주세요."
                last == null -> "아직 ADE에 해결을 맡기지 않았습니다."
                last.number == detail.task.fixNumber && detail.task.status == TaskStatus.FAILED -> "ADE가 마지막으로 한 일(${label})이 실패했습니다: ${detail.task.failureReason.orEmpty().lineSequence().first()}"
                last.number == detail.task.fixNumber && detail.task.status == TaskStatus.CANCELED -> "ADE가 마지막으로 한 일(${label})은 도중에 취소됐습니다."
                last.headCommit == detail.pullRequest?.headCommit && last.result == FixResult.NO_CHANGES -> "이 커밋에서 ADE가 한 일(${label})은 고친 것 없이 끝났습니다."
                else -> "전에 ADE가 이 PR을 고친 적이 있고, 그 뒤에 다시 충돌했습니다.".takeIf { last.result == FixResult.PUSHED } ?: "전에 맡긴 일은 고치지 않고 끝났습니다."
            }
        }

        private fun choicesOf(detail: ConflictDetail, changes: ComparedChanges?, recommended: Boolean): List<ConflictChoice> {
            val task: Task = detail.task
            val base: String = task.baseBranch
            val lost: List<String> = changes?.let { lostOf(it, base) }.orEmpty()
            val more: Int = (lost.size - MAX_LISTED).coerceAtLeast(0) + (changes?.omittedOthers ?: 0)
            return listOf(
                ConflictChoice(
                    "keep", "$base 쪽 남기기", recommended,
                    listOfNotNull(
                        "GitHub에서 PR을 병합하지 않고 닫습니다. ${base}의 내용은 그대로 남습니다.",
                        when {
                            changes == null -> "PR에만 있는 변경은 사라집니다. 무엇인지는 비교하지 못해 알 수 없으니 PR에서 확인해 주세요."
                            changes.contained -> "사라지는 변경이 없습니다."
                            lost.isEmpty() -> null
                            else -> "PR에만 있는 이 변경이 사라집니다."
                        },
                    ),
                    lost = lost.take(MAX_LISTED) + listOfNotNull(
                        more.takeIf { it > 0 }?.let { "외 ${it}개 파일" },
                        changes?.omittedConflicts?.takeIf { it > 0 }?.let { "비교하지 않은 충돌 파일 ${it}개에도 PR에만 있는 변경이 있을 수 있습니다" },
                    ),
                    notes = listOfNotNull(
                        "PR을 닫아도 이슈(#${task.issueNumber})는 바뀌지 않습니다.",
                        detail.waiting.ifEmpty { null }?.let { waiting -> "이 PR의 병합을 기다리는 작업 ${waiting.size}개(${listed(waiting.map { "#${it.issueNumber}" }, 0)})는 시작하지 못합니다." },
                    ),
                ),
                ConflictChoice(
                    "ask", "ADE에 맡기기", recommended = false,
                    listOfNotNull(
                        "ADE가 양쪽을 합쳐 PR에 커밋을 더합니다. PR의 커밋이 바뀌고 모델을 쓰는 비용이 듭니다.",
                        if (detail.hold == null) "초안을 복사해 필요한 내용을 수정한 뒤 PR에 댓글로 작성하면 시작합니다. 이 화면에서는 댓글이 등록되지 않습니다." else "프로젝트가 일을 맡지 않는 동안에는 댓글을 써도 시작하지 않습니다.",
                    ),
                    draft = ConflictDraft.of(changes, base),
                ),
                ConflictChoice(
                    "fix", "직접 고치기", recommended = false,
                    listOf("PR의 브랜치에 기준 브랜치($base)를 합치고 충돌을 고쳐 푸시합니다. ADE를 실행하지 않습니다."),
                    commands = "git fetch origin\ngit switch ${task.branchName}\ngit merge origin/$base",
                ),
            )
        }

        // 기준 branch 쪽을 남기면 사라지는 PR의 변경. 파일마다 한 줄이다.
        private fun lostOf(changes: ComparedChanges, base: String): List<String> = changes.conflicts.filter { !it.contained }.map { file ->
            val lines: Int = file.regions.sumOf { it.headOnly }
            "${file.path}: " + when {
                file.kind == ConflictKind.DELETED_IN_PULL_REQUEST -> "PR이 지운 파일이 남습니다"
                file.kind == ConflictKind.DELETED_IN_BASE -> "PR이 ${if (file.patch != null || file.renamedBy == null) "고친 내용" else "바꾼 이름"}. 파일은 ${base}에서 지워진 채로 남습니다"
                file.hidden != null || file.omittedRegions > 0 -> "PR의 변경"
                lines > 0 && file.patch != null -> "충돌한 곳에서 PR에만 있는 줄 ${lines}개와 그 밖의 변경"
                lines > 0 -> "PR에만 있는 줄 ${lines}개"
                file.patch != null -> "충돌하지 않은 부분에서 PR이 변경한 내용"
                file.renamedBy == ConflictSide.PULL_REQUEST || file.modeChanged -> null
                else -> "PR이 지우거나 순서를 바꾼 줄"
            }.let { listOfNotNull(it, "바꾼 이름(전의 이름 ${file.previousPath})".takeIf { file.renamedBy == ConflictSide.PULL_REQUEST && file.kind != ConflictKind.DELETED_IN_BASE }, "실행 권한".takeIf { file.modeChanged }) }.joinToString()
        } + changes.others.map { "${it.path}: ${labelOf(it.change)}" }

        private fun listed(names: List<String>, omitted: Int): String =
            names.take(MAX_LISTED).joinToString() + (names.size - MAX_LISTED).coerceAtLeast(0).plus(omitted).let { if (it > 0) " 외 ${it}개" else "" }
    }
}

private fun short(commit: String): String = commit.take(7)

private fun labelOf(change: FileChange): String = when (change) {
    FileChange.ADDED -> "PR이 더한 파일"
    FileChange.MODIFIED -> "PR이 고친 것"
    FileChange.DELETED -> "PR이 지운 파일"
    FileChange.RENAMED -> "PR이 이름을 바꾼 파일"
}

private fun messageOf(hidden: HiddenReason): String = when (hidden) {
    HiddenReason.BINARY -> "글이 아닌 파일이라 내용을 보여 줄 수 없습니다. GitHub에서 확인해 주세요."
    HiddenReason.ENCODING -> "UTF-8이 아닌 글이라 내용을 비교하지 않았습니다. GitHub에서 확인해 주세요."
    HiddenReason.TOO_BIG -> "1MB가 넘는 파일이라 내용을 비교하지 않았습니다. GitHub에서 확인해 주세요."
    HiddenReason.SUBMODULE -> "서브모듈이 서로 다른 커밋을 가리킵니다. ADE가 풀 수 없으니 직접 골라 주세요."
    HiddenReason.OMITTED -> "한 화면에 보여 줄 양을 넘어 내용은 넣지 않았습니다. GitHub에서 확인해 주세요."
    HiddenReason.UNSPLIT -> "어느 구간이 충돌했는지 나누지 못했습니다. GitHub에서 확인해 주세요."
    HiddenReason.MODE_ONLY -> "내용은 그대로고 실행 권한만 바뀌었습니다."
}

class ConflictLink(
    val label: String,
    val href: String,
)

// 견준 두 commit으로 여는 GitHub의 주소.
class ConflictLinks(private val task: Task, pullRequest: PullRequest?, private val commits: ComparedCommits?, private val site: GitHubSite) {
    val pullRequest: ConflictLink? = pullRequest?.let { ConflictLink("PR #${it.number}", site.pullRequest(task.repo, it.number)) }

    fun base(comparison: ConflictComparison): ConflictLink = checkNotNull(comparison.commits).base.let { ConflictLink(short(it), site.commit(task.repo, it)) }

    fun head(comparison: ConflictComparison): ConflictLink = checkNotNull(comparison.commits).head.let { ConflictLink(short(it), site.commit(task.repo, it)) }

    fun baseFile(path: String): String = site.file(task.repo, checkNotNull(commits).base, path)

    fun headFile(path: String): String = site.file(task.repo, checkNotNull(commits).head, path)
}

// 고를 수 있는 것 하나와 그 결과. 이 화면에서 하지 않는다.
class ConflictChoice(
    val id: String,
    val title: String,
    val recommended: Boolean,
    val results: List<String>,
    // 고르면 사라지는 것.
    val lost: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
    // PR에 댓글로 쓸 글.
    val draft: String? = null,
    val commands: String? = null,
)

class ConflictFileView(
    val number: Int,
    val path: String,
    val summary: String,
    // git이 알려 준 글.
    val detail: String?,
    val regions: List<ConflictRegionView>,
    val omittedRegions: Int,
    val patch: TextView?,
    val patchLabel: String,
    val hidden: String?,
    // 그쪽에 파일이 없으면 없다.
    val baseHref: String?,
    val headHref: String?,
) {
    companion object {
        fun of(number: Int, file: ConflictedFile, base: String, links: ConflictLinks) = ConflictFileView(
            number, file.path,
            summary = when (file.kind) {
                ConflictKind.BOTH_CHANGED -> if (file.hidden == null) "양쪽이 같은 곳을 다르게 고쳤습니다." else "양쪽이 이 파일을 각각 고쳤습니다."
                ConflictKind.BOTH_ADDED -> "양쪽이 같은 이름의 파일을 각각 더했습니다."
                ConflictKind.DELETED_IN_PULL_REQUEST -> "PR은 이 파일을 지웠고 ${base}에서는 ${if (file.patch != null || file.hidden != null || file.renamedBy == null) "고쳤습니다" else "이름을 바꿨습니다"}."
                ConflictKind.DELETED_IN_BASE -> "${base}에서는 이 파일을 지웠고 PR은 ${if (file.patch != null || file.hidden != null || file.renamedBy == null) "고쳤습니다" else "이름을 바꿨습니다"}."
                ConflictKind.OTHER -> "이름을 바꾼 것처럼 줄로 비교할 수 없는 충돌입니다."
            } + listOfNotNull(
                file.renamedBy?.let { " ${if (it == ConflictSide.BASE) "${base}에서" else "PR에서"} 바꾸기 전의 이름은 ${file.previousPath}입니다." },
                (if (file.kind == ConflictKind.BOTH_ADDED) " 양쪽의 실행 권한이 다릅니다." else " PR은 실행 권한도 바꿨습니다.").takeIf { file.modeChanged },
                " 양쪽의 줄바꿈 문자(CRLF와 LF)가 달라, 같아 보이는 줄도 다른 줄로 나옵니다.".takeIf { file.mixedLineEndings },
                " PR의 변경은 ${base}에 이미 모두 있습니다.".takeIf { file.contained },
            ).joinToString(""),
            file.detail,
            file.regions.mapIndexed { index, region -> ConflictRegionView.of("$number-${index + 1}", region, base) },
            file.omittedRegions,
            file.patch?.let { TextView.ofPatch(it) },
            patchLabel = when (file.kind) {
                ConflictKind.DELETED_IN_PULL_REQUEST -> "${base}에서 고친 것"
                ConflictKind.DELETED_IN_BASE -> "PR이 고친 것"
                else -> if (file.hidden == null) "이 파일에서 충돌하지 않은 PR의 변경" else "PR이 고친 것"
            },
            file.hidden?.let { messageOf(it) },
            baseHref = if (file.kind == ConflictKind.DELETED_IN_BASE || file.kind == ConflictKind.OTHER) null else links.baseFile(file.previousPath?.takeIf { file.renamedBy == ConflictSide.PULL_REQUEST } ?: file.path),
            headHref = if (file.kind == ConflictKind.DELETED_IN_PULL_REQUEST || file.kind == ConflictKind.OTHER) null else links.headFile(file.previousPath?.takeIf { file.renamedBy == ConflictSide.BASE } ?: file.path),
        )
    }
}

class ConflictRegionView(
    val id: String,
    val base: TextView,
    val baseNote: String,
    val head: TextView,
    val headNote: String,
    val ancestor: TextView,
) {
    companion object {
        fun of(id: String, region: ConflictedRegion, base: String) = with(region) {
            ConflictRegionView(
                id, TextView.ofSide(this.base), noteOf(baseOnly, "PR 쪽만 남기면 사라집니다."), TextView.ofSide(head),
                if (contained) "모두 ${base} 쪽에도 있습니다." else noteOf(headOnly, "$base 쪽만 남기면 사라집니다."), TextView.ofSide(ancestor),
            )
        }

        private fun noteOf(only: Int, lost: String): String = if (only == 0) "이쪽에만 있는 줄은 없습니다." else "이쪽에만 있는 줄 ${only}개는 $lost"
    }
}

// 줄마다 앞에 표시를 붙인 글. 색이 보이지 않아도 구분된다.
class TextView(
    val lines: List<LineView>,
    val omittedLines: Int,
) {
    companion object {
        fun ofSide(text: ComparedText) = TextView(text.lines.map { LineView("${if (it.only) "+ " else "  "}${it.text}\n", if (it.only) "only" else null) }, text.omittedLines)

        fun ofPatch(text: ComparedText) = TextView(text.lines.map { LineView("${it.text}\n", if (!it.only) null else if (it.text.startsWith("-")) "gone" else "only") }, text.omittedLines)
    }
}

class LineView(
    val text: String,
    val mark: String?,
)

class UnmergedFileView(
    val number: Int,
    val path: String,
    val label: String,
    val previousPath: String?,
    val patch: TextView?,
    val hidden: String?,
    // 지운 파일이면 없다.
    val href: String?,
) {
    companion object {
        fun of(number: Int, file: UnmergedFile, links: ConflictLinks) =
            UnmergedFileView(number, file.path, labelOf(file.change), file.previousPath, file.patch?.let { TextView.ofPatch(it) }, file.hidden?.let { messageOf(it) }, if (file.change == FileChange.DELETED) null else links.headFile(file.path))
    }
}

// 기준 branch에 들어온 commit. PR 번호를 알면 PR로 보낸다.
class LandedView(
    val id: String,
    val title: String,
    val label: String,
    val href: String,
    val at: Moment,
    val paths: String,
) {
    companion object {
        fun of(landed: LandedCommit, repo: String, site: GitHubSite, times: Times) = with(landed) {
            LandedView(
                commit, title, pullRequest?.let { "PR #$it" } ?: short(commit), pullRequest?.let { site.pullRequest(repo, it) } ?: site.commit(repo, commit), times.moment(committedAt), paths.joinToString(),
            )
        }
    }
}

class MergedView(
    val taskId: String,
    val number: Int,
    val href: String,
    val scope: String?,
    val at: Moment?,
) {
    companion object {
        fun of(merged: MergedWork, site: GitHubSite, times: Times) =
            with(merged) { MergedView(task.id.value, pullRequest.number, site.pullRequest(task.repo, pullRequest.number), task.scope, pullRequest.endedAt?.let { times.moment(it) }) }
    }
}

class ComparedView(
    val base: ConflictLink,
    val head: ConflictLink,
    val ancestor: ConflictLink,
    val at: Moment,
    val checked: Moment,
)
