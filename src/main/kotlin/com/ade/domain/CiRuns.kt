package com.ade.domain

// commit에서 돌린 CI. GitHub Actions만 본다. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface CiRuns {
    // 그 commit의 CI가 지금 어떤지. 아직 없으면 null이다.
    fun readStatus(repository: RepositoryRef, commit: String): CiStatus?

    // 그 commit에 뒤의 실행이 대신한 취소된 실행이 남아 있는지. readStatus는 그것을 세지 않지만, GitHub는 통과하지 못한 검사로 본다.
    fun hasReplacedRun(repository: RepositoryRef, commit: String): Boolean

    // 그 branch에 push해 돌린 CI만 본다. 정해 둔 시각이나 댓글로 도는 workflow도 기준 branch의 마지막 commit에 기록되는데, 그 코드와 상관없이 실패한다.
    fun readPushStatus(repository: RepositoryRef, branch: String, commit: String): CiStatus?

    // 준 commit 가운데, 거기서 통과하지 않은 workflow가 그 branch에서 모두 다시 통과한 것. push로 돈 것만 본다.
    // branch의 마지막 commit이 통과한 것만으로는 모른다. 문서만 고친 commit에서는 실패했던 workflow가 돌지 않기도 한다.
    fun findRecovered(repository: RepositoryRef, branch: String, commits: Set<String>): Set<String>

    // 실패한 job과 그 로그. CI가 FAILED일 때 부른다.
    fun findFailedJobs(repository: RepositoryRef, commit: String): List<FailedJob>

    // 기준 branch의 것. readPushStatus가 FAILED일 때 부른다. 보는 까닭은 readPushStatus와 같다. 댓글로 돈 workflow의 로그에는 아무나 쓴 글이 찍히기도 한다.
    fun findFailedPushJobs(repository: RepositoryRef, branch: String, commit: String): List<FailedJob>
}

enum class CiStatus {
    // 하나라도 끝나지 않았다. 기준 branch의 것(readPushStatus)이면 끝난 것 가운데 실패한 것은 없다.
    RUNNING,
    PASSED,
    // 모두 끝났고, 실패했거나 시간을 넘긴 것이 있다.
    FAILED,
    // 모두 끝났고 실패한 것은 없지만, 취소됐거나 승인을 기다리는 것이 있다. 코드를 고쳐 풀 일이 아니다.
    STOPPED,
}

class FailedJob(
    val name: String,
    // 실패한 단계. 알 수 없으면 없다.
    val step: String?,
    // 실패한 테스트의 이름과 마지막 오류까지의 끝부분. runner가 도중에 사라졌거나 오래됐으면 없다.
    val log: String?,
)
