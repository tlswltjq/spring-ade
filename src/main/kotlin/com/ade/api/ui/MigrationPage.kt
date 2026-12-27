package com.ade.api.ui

import com.ade.domain.MappingPreview
import com.ade.domain.MigrationNotice
import com.ade.domain.MigrationProblem
import com.ade.domain.OldRecords
import com.ade.domain.Project
import com.ade.domain.ProjectState

// 옛 기록을 옮기는 화면에 보여 줄 것.
class MigrationPage(
    val records: List<OldRecordsRow>,
    // 옮길 곳으로 고를 수 있는 프로젝트. 일을 맡거나 멈춰 둔 것이다.
    val projects: List<MigrationTarget>,
    // 고른 것의 미리 보기. 고르지 않았으면 없다.
    val preview: MigrationPreviewRow?,
) {
    companion object {
        fun of(old: List<OldRecords>, projects: List<Project>, chosen: MappingPreview?) = MigrationPage(
            old.map { OldRecordsRow(it.name, describe(it)) },
            projects.filter { it.state == ProjectState.READY || it.state == ProjectState.PAUSED }.map { MigrationTarget(it.id.value, it.repository.name) },
            chosen?.let { found ->
                MigrationPreviewRow(
                    found.mapping.oldName, found.mapping.projectId.value, projects.first { it.id == found.mapping.projectId }.repository.name,
                    describe(found.records), found.problems.map(::describe), found.notices.map(::describe),
                )
            },
        )

        private fun describe(records: OldRecords): String = with(records) { "작업 ${tasks.values.sum()}개, 분석 ${analyses.values.sum()}개, 열린 PR ${openPullRequests}개. 끝나지 않은 것은 ${unfinished}개" }

        private fun describe(problem: MigrationProblem): String = when (problem) {
            MigrationProblem.RUNNING -> "실행 중인 작업이나 분석이 있습니다. 끝나거나 취소한 뒤에 옮깁니다."
            MigrationProblem.DUPLICATE_NAME -> "한 이름을 두 번 골랐습니다."
            MigrationProblem.PROJECT_NOT_ACTIVE -> "프로젝트가 일을 맡거나 멈춰 둔 상태가 아닙니다. 먼저 설정을 확인하고 활성화합니다."
            MigrationProblem.ACTIVE_OVERLAP -> "같은 이슈의 끝나지 않은 일이 프로젝트에 이미 있습니다. 하나를 취소한 뒤에 옮깁니다."
        }

        private fun describe(notice: MigrationNotice): String = when (notice) {
            MigrationNotice.RENAMED -> "저장소의 이름이 다릅니다. 이름이 바뀐 같은 저장소가 맞는지 확인합니다."
            MigrationNotice.BASE_BRANCH_CHANGED -> "끝나지 않은 작업의 기준 branch가 프로젝트의 설정과 다릅니다. 그 작업은 접수할 때의 branch를 그대로 씁니다."
            MigrationNotice.WATCH_KEPT -> "프로젝트를 멈춘 적이 있어, 댓글을 어디까지 읽었는지는 옮기지 않습니다."
        }
    }
}

class OldRecordsRow(
    val name: String,
    val summary: String,
)

class MigrationTarget(
    val id: String,
    val name: String,
)

class MigrationPreviewRow(
    val name: String,
    val projectId: String,
    val projectName: String,
    val summary: String,
    // 하나라도 있으면 옮길 수 없다.
    val problems: List<String>,
    val notices: List<String>,
)
