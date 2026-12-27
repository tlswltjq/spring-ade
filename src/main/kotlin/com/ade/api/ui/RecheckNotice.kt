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
            val others: List<RecheckLine> = result.blocked.map { line(it.project, Badge("접근 불가", "critical"), "${it.reason} 실행 중이던 일이 있으면 취소했습니다.") } +
                result.reachable.map { line(it, Badge("아직 멈춤", "warning"), "이제 볼 수 있습니다. 다시 쓰려면 그 프로젝트에서도 권한을 다시 확인합니다.") }
            return RecheckNotice(listOfNotNull(ownLine(result)) + others.take(MAX_OTHERS), maxOf(others.size - MAX_OTHERS, 0))
        }

        // 버튼 옆에 적을, 함께 확인하는 범위.
        fun describe(scope: RecheckScope): String {
            if (scope.others.isEmpty()) return "다시 확인하면 ${scope.account} 계정에 설치한 GitHub App의 권한을 봅니다."
            val names: String = scope.others.take(MAX_NAMES).joinToString { it.repository.name } + if (scope.others.size > MAX_NAMES) " 외 ${scope.others.size - MAX_NAMES}개" else ""
            return "다시 확인하면 ${scope.account} 계정에 설치한 GitHub App 전체의 권한을 봅니다. 같은 설치의 $names 프로젝트도 볼 수 없게 됐으면 바로 멈추고, 실행 중인 일을 취소합니다."
        }

        private fun ownLine(result: RecheckResult): RecheckLine? = when {
            result.project.state == ProjectState.BLOCKED -> line(result.project, Badge("접근 불가", "critical"), "아직 볼 수 없어 멈춘 채로 둡니다.")
            result.unblocked -> line(
                result.project, Badge("접근 복구", "good"),
                "권한을 되찾았습니다." + when (result.project.state) {
                    ProjectState.PAUSED -> " 다시 시작해야 일을 맡습니다."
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
