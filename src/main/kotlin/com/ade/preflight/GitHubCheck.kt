package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.domain.AdeMode
import com.ade.domain.Check
import com.ade.domain.GitHubApp
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import com.ade.domain.WorkspaceRoot
import com.ade.storage.GitClones
import com.ade.storage.GitHubApi
import com.ade.storage.connectGitHubApp
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpRequest
import org.springframework.http.MediaType
import org.springframework.util.FileSystemUtils
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse
import tools.jackson.databind.JsonNode

// 저장소마다 서버가 할 일을 token으로 할 수 있는지 본다: 이슈 읽기, 기준 branch 받기, push, PR 열기, 이슈에 답하기, CI의 로그 읽기.
// GitHub에 아무것도 만들지 않는다.
class GitHubCheck(
    private val settings: Settings,
    private val clock: Clock,
) {
    fun run(): List<Finding> = if (settings.properties.mode == AdeMode.APP) app() else token()

    // id와 private key가 같은 App의 것인지 본다. 저장소마다의 권한은 등록할 때 본다.
    private fun app(): List<Finding> {
        val identity: GitHubAppIdentity = try {
            AdeConfiguration().gitHubAppIdentity(settings.properties)
        } catch (e: IllegalArgumentException) {
            return listOf(skipped("쓸 수 있는 GitHub App의 설정이 없습니다."))
        }
        return try {
            val found: List<GitHubInstallation> = connectGitHubApp(AdeConfiguration().gitHubEndpoint(settings.properties), identity, clock).findInstallations()
            listOf(ok("GitHub App으로 연결했습니다. 설치한 계정은 ${found.size}개입니다.")) + found.mapNotNull(::permissionProblem)
        } catch (e: GitHubUnavailableException) {
            listOf(fail("GitHub에 연결하지 못했습니다: ${e.message}", "인터넷 연결을 확인하고 다시 실행합니다."))
        } catch (e: IllegalStateException) {
            listOf(fail("GitHub가 App을 받아들이지 않았습니다: ${e.message}", "ade.app.id와 private key가 같은 App의 것인지, 이 컴퓨터의 시계가 맞는지 확인합니다."))
        }
    }

    // 하나라도 모자라면 저장소의 token을 하나도 받지 못한다.
    private fun permissionProblem(installation: GitHubInstallation): Finding? {
        val missing: Map<String, String> = GitHubApp.PERMISSIONS.filter { (name, level) -> installation.permissions[name].let { it != level && it != "write" } }
        if (missing.isEmpty()) return null
        return fail(
            "${installation.accountLogin}에 설치한 App에 권한이 모자랍니다: ${missing.entries.joinToString(", ") { "${it.key}=${it.value}" }}",
            "docs/running.md의 \"GitHub App으로 켜기\"를 보고 App의 권한을 고친 뒤, 그 계정의 설치 화면에서 새 권한을 승인합니다.",
        )
    }

    private fun token(): List<Finding> {
        val credentials: GitHubCredentialProvider = try {
            AdeConfiguration().gitHubCredentials(settings.properties)
        } catch (e: IllegalArgumentException) {
            return listOf(skipped("쓸 수 있는 token이 없습니다."))
        }
        if (settings.repositories.isEmpty()) return listOf(skipped("확인할 저장소가 없습니다."))
        val kind: List<Finding> =
            if (settings.properties.github.token.orEmpty().startsWith("github_pat_")) emptyList()
            else listOf(warn("fine-grained token이 아닌 것 같습니다. 고르지 않은 저장소까지 고칠 수 있습니다.", CREATE_TOKEN))
        return try {
            kind + settings.repositories.flatMap { Repository(credentials, it).findings() }
        } catch (e: ResourceAccessException) {
            // 설명에 요청의 주소만 있다.
            kind + fail("GitHub에 연결하지 못했습니다: ${e.message}", "인터넷 연결을 확인하고 다시 실행합니다.")
        }
    }

    private inner class Repository(private val credentials: GitHubCredentialProvider, private val repository: AdeProperties.Repository) {
        private val name: String = repository.name
        private val ref = RepositoryRef(name)
        private val endpoint: GitHubEndpoint = AdeConfiguration().gitHubEndpoint(settings.properties)
        private val client: RestClient = GitHubApi(endpoint, credentials).open(ref).rest

        fun findings(): List<Finding> {
            val answer: Answer = get("")
            val problem: Finding? = when (answer.status) {
                200 -> {
                    val actual: String = answer.body?.path("full_name")?.asString("").orEmpty()
                    when {
                        actual != name -> fail("저장소의 이름이 다릅니다: $name", "GitHub에 적힌 대로 ${actual}로 고칩니다. 대소문자까지 같아야 합니다.")
                        answer.body?.path("archived")?.asBoolean(false) == true -> fail("$name 은 보관된(archived) 저장소라 고칠 수 없습니다.", "GitHub에서 보관을 풀거나 다른 저장소를 적습니다.")
                        else -> null
                    }
                }
                301 -> fail("$name 의 이름이 바뀌었거나 옮겨졌습니다.", "GitHub에서 지금의 이름을 확인해 고칩니다.")
                401 -> fail("GitHub가 token을 거절했습니다. 기한이 지났거나 잘못 복사했습니다.", CREATE_TOKEN)
                else -> fail("$name 을 볼 수 없습니다(${answer.status}).", "이름이 맞는지, token을 만들 때 이 저장소를 골랐는지 확인합니다.")
            }
            if (problem != null) return listOf(problem)
            val found: List<Finding> = listOfNotNull(issues()) + git() + listOfNotNull(pullRequests(), replies(), ciLogs(), expiry(answer))
            return if (found.any { it.level == Level.FAIL }) found else listOf(ok("$name: 이슈 읽기, ${repository.baseBranch} 받기, push, PR 열기를 할 수 있습니다.")) + found
        }

        private fun issues(): Finding? = when (val status: Int = get("/issues?per_page=1").status) {
            200 -> null
            410 -> fail("${name}에서 이슈를 쓰지 않습니다.", "GitHub의 저장소 설정에서 Issues를 켭니다.")
            else -> fail("${name}의 이슈를 읽을 수 없습니다($status).", "token에 Issues 읽기 권한을 줍니다.")
        }

        // 서버가 쓰는 것과 같은 git과 설정으로 연결한다.
        private fun git(): List<Finding> {
            val directory: Path = Files.createTempDirectory("ade-preflight")
            try {
                val clones = GitClones(endpoint, credentials, WorkspaceRoot(directory))
                val branch: String = repository.baseBranch
                try {
                    if (clones.runRemoteIn(directory, ref) { url -> listOf("ls-remote", url, "refs/heads/$branch") }.isBlank()) {
                        return listOf(fail("${name}에 $branch branch가 없습니다.", "ade-local.yml의 base-branch를 고칩니다."))
                    }
                } catch (e: IllegalStateException) {
                    return listOf(fail("git으로 $name 에 연결하지 못했습니다: ${e.message}", "token에 Contents 권한이 있는지 확인합니다."))
                }
                return listOfNotNull(push(clones, directory)) + checkPaths()
            } finally {
                FileSystemUtils.deleteRecursively(directory)
            }
        }

        // 이름이 틀린 폴더의 검증은 조용히 빠진다. 앞으로 만들 폴더일 수도 있어 FAIL로 보지 않는다.
        private fun checkPaths(): List<Finding> {
            val folders: Set<String> = repository.checks.flatMap { it.paths }.toSet() - Check.ROOT
            val answers: Map<String, Answer> = (folders + repository.checks.flatMap { it.dependsOn }).associateWith { contents(it) }
            // 폴더면 그 안의 목록으로, 파일이면 값 하나로 답한다. paths에는 폴더만 된다.
            val missing: Set<String> = answers.filter { (path, answer) -> answer.status == 404 || (path in folders && answer.body?.isArray == false) }.keys
            val unknown: Set<String> = answers.filterValues { it.status !in setOf(200, 404) }.keys
            return listOfNotNull(
                missing.ifEmpty { null }?.let {
                    warn(
                        "${name}의 ${repository.baseBranch}에 없는 것이 checks에 있습니다: ${it.joinToString()}. 이름이 틀렸으면 거기에 걸린 검증이 빠집니다.",
                        "ade-local.yml의 checks에서 paths(폴더만)와 depends-on(폴더나 파일)을 확인합니다. 앞으로 만들 것이면 그대로 둡니다.",
                    )
                },
                unknown.ifEmpty { null }?.let { skipped("${name}의 checks에 적은 것이 있는지 확인하지 못했습니다: ${it.joinToString()}") },
            )
        }

        // 이름에 {}가 있어도 그대로 보내도록, 경로도 변수로 넘긴다.
        private fun contents(path: String): Answer {
            val names: List<String> = path.split("/")
            return client.get().uri {
                it.path("/contents").pathSegment(*Array(names.size) { index -> "{name$index}" }).queryParam("ref", "{branch}")
                    .build(*names.toTypedArray(), repository.baseBranch)
            }.exchange(::answer)
        }

        // GitHub는 push를 시작하는 첫 요청에서 권한을 본다. --dry-run은 그 답만 받고 아무것도 보내지 않는다.
        private fun push(clones: GitClones, directory: Path): Finding? {
            // 서버처럼 이 컴퓨터의 hook과 서명 설정을 타지 않게 commit을 만든다.
            clones.git.run(directory, "init", "--quiet")
            val tree: String = clones.git.run(directory, "hash-object", "-w", "-t", "tree", "--stdin").trim()
            val commit: String = clones.git.run(directory, "-c", "user.name=ade", "-c", "user.email=ade@localhost", "commit-tree", tree, "-m", "preflight").trim()
            return try {
                clones.runRemoteIn(directory, ref) { url -> listOf("push", "--dry-run", "--quiet", url, "$commit:refs/heads/$NO_BRANCH") }
                null
            } catch (e: IllegalStateException) {
                fail("${name}에 push할 수 없습니다: ${e.message}", "token에 Contents 쓰기(Read and write) 권한을 줍니다.")
            }
        }

        // 없는 branch로 요청한다. 권한이 있으면 GitHub가 branch를 찾지 못해 422로, 없으면 403으로 거절한다.
        private fun pullRequests(): Finding? {
            val answer: Answer = client.post().uri("/pulls").contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("title" to "ade preflight", "head" to NO_BRANCH, "base" to repository.baseBranch))
                .exchange { _, response -> Answer(response.statusCode.value(), response.headers, null) }
            return if (answer.status == 422) null
            else fail("${name}에 PR을 열 권한이 없습니다(${answer.status}).", "token에 Pull requests 쓰기(Read and write) 권한을 줍니다.")
        }

        // 제목이 없는 이슈를 만들려고 한다. 권한이 있으면 제목이 없다고 거절하고(422), 없으면 그 전에 거절한다.
        // 없어도 이슈의 댓글로 맡길 수 있다. 답을 달지 못할 뿐이라 FAIL로 보지 않는다.
        private fun replies(): Finding? {
            val status: Int = client.post().uri("/issues").contentType(MediaType.APPLICATION_JSON).body(emptyMap<String, String>()).exchange { _, response -> response.statusCode.value() }
            return if (status == 422) null
            else warn("${name}의 이슈에 댓글을 달 권한이 없습니다($status). 이슈의 댓글로 맡기면 답을 받지 못합니다.", "token에 Issues 쓰기(Read and write) 권한을 줍니다.")
        }

        // 마지막으로 끝난 CI에서 실제로 돈 job 하나의 로그를 요청한다. 권한이 있으면 로그의 주소를 준다(302). 주소는 열지 않는다.
        // 없어도 작업은 PR까지 간다. CI 실패를 고치지 못할 뿐이라 FAIL로 보지 않는다.
        private fun ciLogs(): Finding? {
            val denied: Finding = warn("${name}의 CI 로그를 읽을 권한이 없습니다. CI가 실패한 PR을 자동으로 수정하지 못합니다.", "token에 Actions 읽기 권한을 줍니다.")
            val unknown: Finding = skipped("${name}에서 끝난 GitHub Actions를 찾지 못해 CI 로그를 읽을 수 있는지 확인하지 못했습니다.")
            val runs: Answer = get("/actions/runs?status=completed&per_page=1")
            if (runs.status == 403) return denied
            val run: Long = runs.body?.path("workflow_runs")?.firstOrNull()?.path("id")?.asLong() ?: return unknown
            val job: Long = get("/actions/runs/$run/jobs").body?.path("jobs")
                ?.firstOrNull { it.path("conclusion").asString("") in setOf("success", "failure") }?.path("id")?.asLong() ?: return unknown
            return if (get("/actions/jobs/$job/logs").status == 403) denied else null
        }

        private fun expiry(answer: Answer): Finding? {
            val expiresAt: Instant = answer.headers.getFirst("github-authentication-token-expiration")?.let(::parse) ?: return null
            val message = "GitHub token은 ${LocalDate.ofInstant(expiresAt, ZoneId.systemDefault())}까지 쓸 수 있습니다."
            return if (expiresAt.isBefore(clock.instant().plus(Duration.ofDays(7)))) warn(message, CREATE_TOKEN) else ok(message)
        }

        private fun get(path: String): Answer = client.get().uri(path).exchange(::answer)

        private fun answer(request: HttpRequest, response: ConvertibleClientHttpResponse): Answer =
            Answer(response.statusCode.value(), response.headers, if (response.statusCode.value() == 200) response.bodyTo(JsonNode::class.java) else null)
    }

    private class Answer(val status: Int, val headers: HttpHeaders, val body: JsonNode?)

    companion object {
        private const val CREATE_TOKEN =
            "https://github.com/settings/personal-access-tokens/new 에서 대상 저장소만 고르고 Actions 읽기, Issues와 Contents와 Pull requests 쓰기를 준 token을 만들어 ade.github.token에 적습니다."
        private val NO_BRANCH = "ade/preflight-${UUID.randomUUID()}"

        // 예: 2027-01-20 03:12:45 UTC. 시간대는 "+0900"으로도 온다. 모양이 바뀌면 남은 날을 보여 주지 않는다.
        private fun parse(value: String): Instant? = listOf("yyyy-MM-dd HH:mm:ss z", "yyyy-MM-dd HH:mm:ss Z").firstNotNullOfOrNull {
            try {
                ZonedDateTime.parse(value, DateTimeFormatter.ofPattern(it)).toInstant()
            } catch (e: DateTimeParseException) {
                null
            }
        }
    }
}
