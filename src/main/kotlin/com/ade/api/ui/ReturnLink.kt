package com.ade.api.ui

import com.ade.domain.Task
import com.ade.domain.TaskStage
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils

// 작업 상세와 그 PR의 충돌 비교에서 돌아갈 화면. 목록에서 고른 상태와 쪽, 누른 줄(#작업의 id)까지 주소에 있다.
class ReturnLink private constructor(
    // 예: 검토 중 목록으로
    val label: String,
    val href: String,
) {
    // 새로 고치거나 버튼을 누른 뒤에도 돌아갈 곳을 잃지 않게, 작업 상세의 주소에 함께 적는다.
    fun detailOf(taskId: String): String = addTo("/ui/tasks/$taskId")

    // path는 돌아갈 곳을 받는 화면(작업 상세, 충돌 비교)의 주소다.
    fun addTo(path: String): String = "$path?back=${UriUtils.encode(href, StandardCharsets.UTF_8)}"

    companion object {
        // 작업 상세의 주소에 적힌 것. 사람이 고칠 수 있으므로 작업을 여는 link가 있는 화면만 받는다.
        fun of(back: String?): ReturnLink? {
            val address: String = ScreenPath.of(back) ?: return null
            val path: String = address.substringBefore('#').substringBefore('?')
            // 거절된 이유(error)는 그때 한 번만 보여 준다.
            val query: List<String> = address.substringBefore('#').substringAfter('?', "").split('&').filter { it.isNotEmpty() && !it.startsWith("error=") }
            val fragment: String = address.substringAfter('#', "")
            val (place: Place, screen: String) = Place.entries.firstNotNullOfOrNull { place -> place.path.matchEntire(path)?.let { place to it.groupValues[1] } } ?: return null
            val stage: TaskStage? = query.find { it.startsWith("stage=") }?.let { value -> TaskStage.entries.find { it.name == value.substringAfter('=') } }
            return ReturnLink(
                label = if (place == Place.TASKS && stage != null) "${stage.label} 목록으로" else place.label,
                href = screen + (if (query.isEmpty()) "" else query.joinToString("&", "?")) + (if (fragment.isEmpty()) "" else "#$fragment"),
            )
        }

        // 작업을 연 화면(Referer). 작업의 상세나 충돌 비교에서 건너왔으면 그 화면이 돌아갈 곳을 이어받는다. 모르는 곳이면 null이다.
        fun before(referer: String?, host: String?, taskId: String): ReturnLink? {
            val from: URI = try {
                URI(referer ?: return null)
            } catch (_: URISyntaxException) {
                return null
            }
            if (host == null || from.rawAuthority != host) return null
            return of("${from.rawPath}${from.rawQuery?.let { "?$it" }.orEmpty()}#$taskId")
                ?: of(UriComponentsBuilder.fromUri(from).build().queryParams.getFirst("back")?.let { UriUtils.decode(it, StandardCharsets.UTF_8) })
        }

        // 어디서 왔는지 모를 때. 그 프로젝트의 작업 목록이고, 프로젝트가 없으면 그 저장소로 거른 목록이다.
        fun default(task: Task, projectHref: String?): ReturnLink =
            ReturnLink(Place.TASKS.label, (projectHref?.let { "$it/tasks" } ?: TaskListPage.href(task.repo, null)) + "#${task.id.value}")
    }

    // 묶음 1이 돌아갈 화면이다. 그 뒤는 거절된 화면의 주소로, 다시 열 수 없다.
    private enum class Place(val label: String, path: String) {
        PROJECTS("프로젝트 목록으로", "(/ui/projects)"),
        INBOX("할 일로", "(/ui/inbox)"),
        TASKS("작업 목록으로", "(/ui/(?:projects/[^/]+/)?tasks)"),
        OVERVIEW("프로젝트 개요로", "(/ui/projects/[^/]+)"),
        PULL_REQUESTS("PR 목록으로", "(/ui/projects/[^/]+/pulls)"),
        ISSUES("이슈 목록으로", "(/ui/projects/[^/]+/issues)"),
        ISSUE("이슈로", "(/ui/projects/[^/]+/issues/[0-9]+)(?:/tasks|/analyses)?"),
        AUTO_MERGE("자동 병합으로", "(/ui/projects/[^/]+/auto-merge)(?:/.*)?"),
        GOAL("목표로", "(/ui/projects/[^/]+/goals/[^/]+)(?:/.*)?"),
        ANALYSIS("분석으로", "(/ui/analyses/[^/]+)(?:/.*)?"),
        INQUIRY("질문으로", "(/ui/inquiries/[0-9]+)(?:/answer)?"),
        ;

        val path = Regex(path)
    }
}
