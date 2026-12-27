package com.ade.domain

// 설정 파일로 쓰던 때의 저장소 이름 하나를 어느 프로젝트로 옮길지. 이름이 같다고 저절로 잇지 않고 사람이 적는다.
class MigrationMapping(
    // 옛 기록에 적힌 "owner/name".
    val oldName: String,
    val projectId: ProjectId,
)

// 아직 프로젝트로 옮기지 않은 기록. 이름마다 모은 것이다.
class OldRecords(
    val name: String,
    // 하나도 없는 상태는 나오지 않는다.
    val tasks: Map<TaskStatus, Int>,
    val analyses: Map<AnalysisStatus, Int>,
    val openPullRequests: Int,
    // 이슈의 댓글을 어디까지 읽었는지 남아 있다.
    val watched: Boolean,
) {
    val isRunning: Boolean get() = TaskStatus.RUNNING in tasks || AnalysisStatus.RUNNING in analyses

    // 옮긴 뒤에 이어서 할 작업과 분석의 수.
    val unfinished: Int get() = tasks.filterKeys { !it.isEnded && it != TaskStatus.PR_OPENED }.values.sum() + ((analyses[AnalysisStatus.QUEUED] ?: 0) + (analyses[AnalysisStatus.RUNNING] ?: 0))
}

class MigrationPreview(
    val mappings: List<MappingPreview>,
    // 연결을 적지 않은 이름의 기록. 옮기지 않고 그대로 둔다.
    val unmapped: List<OldRecords>,
) {
    val canApply: Boolean get() = mappings.all { it.problems.isEmpty() }
}

class MappingPreview(
    val mapping: MigrationMapping,
    val records: OldRecords,
    // 하나라도 있으면 어느 것도 옮기지 않는다.
    val problems: Set<MigrationProblem>,
    // 옮길 수 있지만 알고 있어야 하는 것.
    val notices: Set<MigrationNotice>,
)

enum class MigrationProblem {
    // 실행 중인 작업이나 분석이 있다.
    RUNNING,

    // 한 이름을 두 번 적었다.
    DUPLICATE_NAME,

    // 프로젝트가 READY나 PAUSED가 아니다. 이어서 할 일이 따를 설정이 없거나 저장소를 볼 수 없다.
    PROJECT_NOT_ACTIVE,

    // 같은 이슈와 범위의 끝나지 않은 일이 프로젝트에 이미 있거나, 함께 옮기는 다른 이름에도 있다.
    ACTIVE_OVERLAP,
}

enum class MigrationNotice {
    // 프로젝트의 저장소 이름이 옛 이름과 다르다. 이름이 바뀐 것이 맞는지 사람이 확인한다.
    RENAMED,

    // 끝나지 않은 작업의 기준 branch가 프로젝트의 지금 설정과 다르다. 작업은 접수할 때의 branch를 그대로 쓴다.
    BASE_BRANCH_CHANGED,

    // 프로젝트를 이미 멈춘 적이 있어, 댓글을 어디까지 읽었는지는 옮기지 않고 프로젝트의 것을 쓴다. 옮기면 멈춘 사이에 쓴 댓글을 하게 된다.
    WATCH_KEPT,
}

// 옮긴 결과. 다시 옮기면 모두 0이다.
class MigrationResult(
    val oldName: String,
    val projectId: ProjectId,
    val tasks: Int,
    val analyses: Int,
)

class MigrationRunningException : RuntimeException()

class MigrationConflictException : RuntimeException()
