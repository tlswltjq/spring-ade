package com.ade.domain

// 저장소를 볼 권한을 다시 확인한 일 하나(ProjectRechecker). 무엇이 바뀌었는지는 여기에 적지 않고 project_audit에서 찾는다.
// 주소에 적혀 사람이 고칠 수 있다. 고쳐도 보는 사람의 프로젝트에 있던 일만 나온다(RecheckReader).
class RecheckId(
    val installationId: Long,
    // 확인하는 동안 적은 기록은 afterAudit보다 뒤이고 lastAudit까지다.
    val afterAudit: Long,
    val lastAudit: Long,
) {
    val value: String get() = "$installationId-$afterAudit-$lastAudit"

    companion object {
        private val SHAPE = Regex("""(\d{1,18})-(\d{1,18})-(\d{1,18})""")

        // 모양이 다르면 null이다.
        fun parse(value: String?): RecheckId? = value?.let { SHAPE.matchEntire(it) }?.destructured?.let { (installationId, after, last) -> RecheckId(installationId.toLong(), after.toLong(), last.toLong()) }
    }
}

// 막힌 프로젝트를 다시 확인하면 함께 확인하는 것. 설치 전체를 GitHub에 맞춘다.
class RecheckScope(
    // 설치한 계정의 이름.
    val account: String,
    // 같은 설치에 있는 같은 workspace의 다른 프로젝트. 보관한 것은 바뀌지 않으므로 뺀다.
    val others: List<Project>,
)

// 다시 확인한 결과. 보는 사람의 workspace에 있고 그 설치에 속한 프로젝트만 있다.
class RecheckResult(
    // 다시 확인한 프로젝트. 지금의 상태다.
    val project: Project,
    // 확인해서 project가 풀렸는지. 다른 프로젝트는 풀지 않는다.
    val unblocked: Boolean,
    // 이번에 막혔고 아직 막혀 있는 다른 프로젝트.
    val blocked: List<BlockedProject>,
    // 막혀 있지만 이제 볼 수 있는 다른 프로젝트. 저마다 다시 확인해야 풀린다.
    val reachable: List<Project>,
)

class BlockedProject(
    val project: Project,
    val reason: String,
)
