package com.ade.api.ui

import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.RecheckResult
import com.ade.domain.RecheckScope

// 권한을 다시 확인한 결과. 하나도 바뀌지 않았으면 lines가 비어 있다.
class RecheckNotice(
    val lines: List<RecheckLine>,
    // 줄이 많아 보이지 않는 프로젝트의 수.
    val hidden: Int,
) {
    companion object {
        private const val MAX_OTHERS = 10
        private const val MAX_NAMES = 3

        fun of(result: RecheckResult): RecheckNotice {
            val others: List<RecheckLine> = result.blocked.map { line(it.project, Badge("Blocked", "critical"), "${it.reason} 실행 중이던 일이 있으면 취소했습니다.") } +
                result.reachable.map { line(it, Badge("Still blocked", "warning"), "이제 볼 수 있습니다. 풀려면 그 프로젝트에서 Recheck access를 누릅니다.") }
            return RecheckNotice(listOfNotNull(ownLine(result)) + others.take(MAX_OTHERS), maxOf(others.size - MAX_OTHERS, 0))
        }

        // 버튼 옆에 적을, 함께 확인하는 범위.
        fun describe(scope: RecheckScope): String {
            if (scope.others.isEmpty()) return "Recheck access는 ${scope.account} 계정에 설치한 App을 확인합니다."
            val names: String = scope.others.take(MAX_NAMES).joinToString { it.repository.name } + if (scope.others.size > MAX_NAMES) " 외 ${scope.others.size - MAX_NAMES}개" else ""
            return "Recheck access는 ${scope.account} 계정에 설치한 App 전체를 확인합니다. 같은 설치의 $names 프로젝트도 볼 수 없게 됐으면 바로 막고, 실행 중인 일을 취소합니다."
        }

        private fun ownLine(result: RecheckResult): RecheckLine? = when {
            result.project.state == ProjectState.BLOCKED -> line(result.project, Badge("Still blocked", "critical"), "아직 볼 수 없어 막힌 채로 둡니다.")
            result.unblocked -> line(
                result.project, Badge("Unblocked", "good"),
                "권한을 되찾았습니다." + when (result.project.state) {
                    ProjectState.PAUSED -> " Resume을 눌러야 일을 맡습니다."
                    ProjectState.DRAFT -> " 설정을 이어서 합니다."
                    else -> ""
                },
            )
            else -> null
        }

        private fun line(project: Project, badge: Badge, text: String) = with(project) { RecheckLine(id.value, repository.name, "/ui/projects/${id.value}", badge, text) }
    }
}

class RecheckLine(
    val id: String,
    val name: String,
    val href: String,
    val badge: Badge,
    val text: String,
)
