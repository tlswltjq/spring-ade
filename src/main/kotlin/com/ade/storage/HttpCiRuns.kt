package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.CheckOutput
import com.ade.domain.CiRuns
import com.ade.domain.CiStatus
import com.ade.domain.FailedJob
import com.ade.domain.RepositoryRef
import com.ade.domain.ResourceCredentials
import com.fasterxml.jackson.annotation.JsonProperty
import java.io.InputStream
import java.net.URI
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub Actions의 결과와 로그를 REST API로 읽는다. 로그를 읽으려면 token에 Actions 읽기 권한이 있어야 한다.
@Component
@ConditionalOnWorker
class HttpCiRuns(
    private val gitHubApi: GitHubApi,
    private val credentials: ResourceCredentials,
) : CiRuns {
    private val logClient: RestClient = anonymousRestClient()

    override fun readStatus(repository: RepositoryRef, commit: String): CiStatus? {
        val runs: List<RunJson> = findRuns(gitHubApi.open(repository), commit)
        return statusOf(runs.filterNot { isReplaced(it, runs) })
    }

    override fun hasReplacedRun(repository: RepositoryRef, commit: String): Boolean {
        // 같은 event로 다시 돌아 취소된 것도 GitHub에는 남는다. findRuns는 그것을 이미 뺐다.
        val runs: List<RunJson> = readAllRuns(gitHubApi.open(repository), "head_sha=$commit")
        return runs.any { isReplaced(it, runs) }
    }

    // push와 pull_request에 모두 도는 workflow가 앞의 실행을 취소하게 해 두면(concurrency) 같은 commit에 취소된 것이 남는다. 뒤의 실행이 그것을 대신한다.
    // 뒤의 것이 건너뛰었으면 대신한 것이 아니다. 손으로 돌렸거나 정해 둔 시각에 돈 것은 하는 일이 다를 수 있어 대신하지 않는다.
    // 승인을 기다리는 것은 사람이 아직 정하지 않은 것이라 그대로 센다.
    private fun isReplaced(run: RunJson, runs: List<RunJson>): Boolean = run.conclusion == "cancelled" &&
        runs.any { it.workflowId == run.workflowId && (it.event == run.event || (it.event in REPLACEABLE && run.event in REPLACEABLE)) && it.runNumber > run.runNumber && it.conclusion !in SKIPPED }

    override fun readPushStatus(repository: RepositoryRef, branch: String, commit: String): CiStatus? {
        val runs: List<RunJson> = findRuns(gitHubApi.open(repository), commit, PUSHED, branch)
        // 고칠 것을 고르는 것이 아니라 깨졌는지만 본다. 다른 workflow가 끝나기를 기다리지 않는다.
        return if (runs.any { it.conclusion in FAILURES }) CiStatus.FAILED else statusOf(runs)
    }

    override fun findRecovered(repository: RepositoryRef, branch: String, commits: Set<String>): Set<String> {
        val gitHub: RepositoryApi = gitHubApi.open(repository)
        // 취소했거나 건너뛴 것은 고쳐졌는지 말해 주지 않는다.
        val latest: Map<Long, RunJson> = readRuns(gitHub, "status=completed$PUSHED", branch).filter { it.conclusion == "success" || it.conclusion in BROKEN }
            .groupBy { it.workflowId }.mapValues { (_, runs) -> runs.maxBy { it.runNumber } }
        return commits.filter { commit ->
            val runs: List<RunJson> = findRuns(gitHub, commit, PUSHED, branch)
            // 실패한 실행을 다시 돌리면 실패는 사라지고 도는 중이거나 취소된 것이 남는다. 무엇이 실패했던 것인지 모르므로, 통과하지 않은 것은 모두 뒤에 통과해야 한다.
            val unsettled: List<RunJson> = runs.filterNot { it.conclusion in SUCCESSES }
            if (unsettled.isEmpty()) statusOf(runs) == CiStatus.PASSED
            else unsettled.all { run -> latest[run.workflowId]?.let { it.conclusion == "success" && it.runNumber > run.runNumber } ?: false }
        }.toSet()
    }

    private fun statusOf(runs: List<RunJson>): CiStatus? =
        when {
            runs.isEmpty() -> null
            // 배포의 승인을 기다리는 것(waiting)은 사람이 누를 때까지 끝나지 않는다. 다른 실행의 실패를 막지 않게 끝난 것으로 본다.
            runs.any { it.status != "completed" && it.status != "waiting" } -> CiStatus.RUNNING
            runs.any { it.conclusion in FAILURES } -> CiStatus.FAILED
            // 모두 건너뛰었으면 아무것도 돌지 않은 것이다. 통과했다고 하지 않는다.
            runs.all { it.conclusion in SUCCESSES } -> CiStatus.PASSED.takeIf { runs.any { it.conclusion == "success" } }
            else -> CiStatus.STOPPED
        }

    override fun findFailedJobs(repository: RepositoryRef, commit: String): List<FailedJob> = gitHubApi.open(repository).let { readFailedJobs(it, findRuns(it, commit)) }

    override fun findFailedPushJobs(repository: RepositoryRef, branch: String, commit: String): List<FailedJob> =
        gitHubApi.open(repository).let { readFailedJobs(it, findRuns(it, commit, PUSHED, branch)) }

    // 로그가 없는 job이 앞에 많아도 로그가 있는 것을 먼저 넘긴다.
    private fun readFailedJobs(gitHub: RepositoryApi, runs: List<RunJson>): List<FailedJob> {
        val jobs: List<JobJson> = runs.filter { it.conclusion in FAILURES }.flatMap { findFailedJobs(gitHub, it.id) }.take(MAX_LOG_READS)
        val found: MutableList<FailedJob> = mutableListOf()
        for (job in jobs) {
            if (found.count { it.log != null } == MAX_JOBS) break
            found += FailedJob(job.name, job.steps.orEmpty().firstOrNull { it.conclusion in FAILURES }?.name, readLog(gitHub, job.id))
        }
        return found.sortedBy { it.log == null }.take(MAX_JOBS)
    }

    private fun findFailedJobs(gitHub: RepositoryApi, runId: Long): List<JobJson> {
        val failed: MutableList<JobJson> = mutableListOf()
        var page = 1
        do {
            val jobs: List<JobJson> = gitHub.get("/actions/runs/$runId/jobs?filter=latest&per_page=$PAGE_SIZE&page=${page++}", object : ParameterizedTypeReference<JobsJson>() {}).jobs
            failed += jobs.filter { it.conclusion in FAILURES }
        } while (jobs.size == PAGE_SIZE && failed.size < MAX_LOG_READS)
        return failed
    }

    // 공개 저장소에서는 누구나 fork에서 같은 commit으로 PR을 열 수 있고, 그 PR의 실행도 같은 commit으로 나온다. PR의 제목과 본문이 로그에 찍히기도 하므로 보지 않는다.
    // 그 commit에서 같은 workflow가 여러 번 돌았으면 마지막 것만 본다. push와 pull_request로 따로 돈 것은 둘 다 본다.
    // 마지막 것이 건너뛰었으면 앞에서 정말 돈 것을 본다. 예: label을 붙여 다시 돌았지만 if로 걸렀다. 그것이 앞의 실패나 취소를 가리지 않는다.
    private fun findRuns(gitHub: RepositoryApi, commit: String, filter: String = "", vararg values: String): List<RunJson> =
        readAllRuns(gitHub, "head_sha=$commit$filter", *values)
            .groupBy { it.workflowId to it.event }.values.map { runs -> runs.filter { it.conclusion !in SKIPPED }.ifEmpty { runs }.maxBy { it.runNumber } }

    // 뒤에 건너뛴 것이 많이 쌓여도 앞의 실패를 놓치지 않게 끝까지 읽는다. GitHub는 조건을 붙이면 1,000개까지만 준다.
    private fun readAllRuns(gitHub: RepositoryApi, filter: String, vararg values: String): List<RunJson> {
        val found: MutableList<RunJson> = mutableListOf()
        for (page: Int in 1..MAX_RUN_PAGES) {
            val runs: List<RunJson> = readPage(gitHub, page, filter, *values)
            found += runs
            if (runs.size < PAGE_SIZE) break
        }
        return found.filter { it.isFrom(gitHub) }
    }

    // 새 것부터 한 쪽만 읽는다.
    private fun readRuns(gitHub: RepositoryApi, filter: String, vararg values: String): List<RunJson> = readPage(gitHub, page = 1, filter, *values).filter { it.isFrom(gitHub) }

    private fun readPage(gitHub: RepositoryApi, page: Int, filter: String, vararg values: String): List<RunJson> =
        gitHub.get("/actions/runs?per_page=$PAGE_SIZE&page=$page&$filter", object : ParameterizedTypeReference<RunsJson>() {}, *values).runs

    private fun RunJson.isFrom(gitHub: RepositoryApi): Boolean = headRepository?.fullName.equals(gitHub.name, ignoreCase = true)

    // GitHub는 로그를 다른 서버에 두고 잠시 쓸 수 있는 주소를 준다. 그 서버에는 token을 보내지 않는다.
    private fun readLog(gitHub: RepositoryApi, jobId: Long): String? {
        val address: URI? = gitHub.rest.get().uri("/actions/jobs/$jobId/logs").exchange { _, response ->
            // runner가 도중에 사라졌거나 오래된 job에는 로그가 없다. 다른 job의 로그로 고칠 수 있다.
            if (response.statusCode.value() in NO_LOG) return@exchange null
            check(response.statusCode.value() == 302) { "status=${response.statusCode}, body=${response.bodyTo(String::class.java)?.take(500)}" }
            checkNotNull(response.headers.location) { "로그의 주소가 없다" }
        }
        if (address == null) return null
        val log: String? = logClient.get().uri(address).exchange { _, response ->
            if (response.statusCode.value() in NO_LOG) return@exchange null
            check(response.statusCode.value() == 200) { "로그를 받지 못했다: status=${response.statusCode}" }
            readUntilError(response.body)
        }
        return log?.let { CheckOutput(credentials.mask(it)).summary(MAX_LOG_LENGTH) }
    }

    // 로그 전체를 memory에 올리지 않는다. 마지막 오류 뒤에는 정리하는 단계의 로그만 있어 버린다. 오류가 없으면 끝까지 읽는다.
    private fun readUntilError(body: InputStream): String {
        val untilError = OutputTail()
        var rest = OutputTail()
        var hasError = false
        body.bufferedReader().forEachLine { raw ->
            val line: String = raw.replace(NOISE, "").take(MAX_LINE_LENGTH)
            rest.append("$line\n")
            if (line.startsWith(ERROR)) {
                untilError.append("${rest.text()}\n")
                rest = OutputTail()
                hasError = true
            }
        }
        return (if (hasError) untilError else rest).text()
    }

    private fun <T : Any> RepositoryApi.get(path: String, type: ParameterizedTypeReference<T>, vararg values: String): T = rest.get().uri(path, *values).exchange { _, response ->
        if (response.statusCode.value() != 200) throw response.failure()
        checkNotNull(response.bodyTo(type)) { "응답이 비어 있다" }
    }

    private class RunsJson(@param:JsonProperty("workflow_runs") val runs: List<RunJson>)

    private class RunJson(
        val id: Long,
        @param:JsonProperty("workflow_id") val workflowId: Long,
        @param:JsonProperty("run_number") val runNumber: Long,
        val event: String,
        // 실행한 branch가 있는 저장소. fork를 지웠으면 없다.
        @param:JsonProperty("head_repository") val headRepository: RepositoryJson?,
        val status: String?,
        // 끝나지 않았으면 없다.
        val conclusion: String?,
    )

    private class RepositoryJson(@param:JsonProperty("full_name") val fullName: String)

    private class JobsJson(val jobs: List<JobJson>)

    private class JobJson(val id: Long, val name: String, val conclusion: String?, val steps: List<StepJson>?)

    private class StepJson(val name: String, val conclusion: String?)

    companion object {
        private val FAILURES: Set<String?> = setOf("failure", "timed_out")

        // workflow 파일이 잘못돼 시작하지 못한 것도 통과한 것이 아니다. 로그가 없어 고칠 것(FAILURES)으로는 세지 않는다.
        private val BROKEN: Set<String?> = FAILURES + "startup_failure"
        private val NO_LOG: Set<Int> = setOf(404, 410)
        private val SKIPPED: Set<String?> = setOf("neutral", "skipped")
        private val SUCCESSES: Set<String?> = SKIPPED + "success"

        // 취소됐을 때 서로 대신할 수 있는 event.
        private val REPLACEABLE: Set<String> = setOf("push", "pull_request")

        // 줄 앞의 시각과 색을 바꾸는 글자.
        private val NOISE = Regex("""^\uFEFF?\d{4}-\d{2}-\d{2}T[\d:.]+Z |\u001B\[[\d;]*[A-Za-z]""")
        private const val ERROR = "##[error]"

        private const val PAGE_SIZE = 100
        private const val MAX_RUN_PAGES = 10
        private const val PUSHED = "&event=push&branch={branch}"

        // agent의 prompt에 들어간다. 다 합쳐도 10만 자를 넘지 않는다.
        private const val MAX_JOBS = 5
        private const val MAX_LOG_READS = 20
        private const val MAX_LINE_LENGTH = 1000
        private const val MAX_LOG_LENGTH = 20_000
    }
}
