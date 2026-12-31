package com.ade.api

import com.ade.ProjectAppTest
import com.ade.TestLogin
import com.ade.application.RegisterAgent
import com.ade.application.RunNextVerification
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.TaskPreparationException
import com.ade.testAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

// 로그인과 CSRF의 확인은 거치지 않는다.
class ProjectApiTest(
    @param:Autowired private val testLogin: TestLogin,
    @param:Autowired private val runNextVerification: RunNextVerification,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired context: WebApplicationContext,
) : ProjectAppTest() {
    private val mvc: MockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    private val json = ObjectMapper()

    @BeforeEach
    fun logIn() {
        testLogin.viewer = viewer
        testLogin.token = token
    }

    @Test
    @DisplayName("저장소를 골라 등록하고, 설정을 저장하고 확인한 뒤 활성화하고 멈춘다")
    fun registersAndActivates() {
        val repository: GitHubRepository = addRepository()
        val candidate: JsonNode = read(get("/api/v1/installations/${viewer.gitHubUserId}/repositories?query=${repository.name}"))["items"].single()
        assertEquals("${repository.id} true false null", listOf("githubRepoId", "isAdmin", "isRegistered", "projectId").joinToString(" ") { candidate[it].asString("null") })
        assertEquals(viewer.login, read(get("/api/v1/installations")).single()["account"].asString())

        val body = """{"installationId":${viewer.gitHubUserId},"githubRepoId":${repository.id}}"""
        val created: MockHttpServletResponse = post("", body)
        val project: String = "/${read(created)["id"].asString()}"
        assertEquals("201 $BASE$project", "${created.status} ${created.getHeader("Location")}")
        assertEquals("200 DRAFT", describe(post("", body)))
        assertEquals("200 develop", get("$BASE$project/suggestion?branch=develop").let { "${it.status} ${read(it)["settings"]["baseBranch"].asString()}" })

        val saved: MockHttpServletResponse = post("$project/revisions", SETTINGS)
        val revision: String = read(saved)["revisionId"].asString()
        assertEquals("201 {\"paths\":[\".\"],\"command\":\"make test\",\"timeLimitSeconds\":900,\"dependsOn\":[]}", "${saved.status} ${read(saved)["settings"]["checks"].single()}")
        assertEquals("409 ADE-059", answer(post("$project/activate", """{"revisionId":"$revision","expectedVersion":1}""")))

        val verifying: MockHttpServletResponse = post("$project/verifications", """{"revisionId":"$revision"}""")
        val location: String = checkNotNull(verifying.getHeader("Location"))
        assertEquals("202 QUEUED false", "${verifying.status} ${read(verifying)["status"].asString()} ${read(verifying)["activate"]}")
        runNextVerification.execute()
        assertEquals("SUCCEEDED", read(get(location))["status"].asString())
        assertEquals("200 SUCCEEDED", post(location.removePrefix(BASE) + "/cancel", "").let { "${it.status} ${read(it)["status"].asString()}" })

        fun version(): Int = read(get("$BASE$project"))["version"].asInt()
        assertEquals("200 READY", describe(post("$project/activate", """{"revisionId":"$revision","expectedVersion":${version()}}""")))
        assertEquals("409 ADE-056", answer(post("$project/pause", """{"expectedVersion":0}""")))
        assertEquals("200 PAUSED", describe(post("$project/pause", """{"expectedVersion":${version()}}""")))
        assertEquals("200 READY", describe(post("$project/resume", """{"expectedVersion":${version()}}""")))
        assertEquals("200 ARCHIVED", describe(post("$project/archive", """{"expectedVersion":${version()}}""")))
        assertEquals("200 DRAFT", describe(post("$project/restore", "")))
        gitHub.remove(repository.id)
        assertEquals("200 BLOCKED", describe(post("$project/recheck", "")))
        assertEquals("409 ADE-057", answer(post("$project/pause", """{"expectedVersion":${version()}}""")))
    }

    @Test
    @DisplayName("PR을 어디까지 맡을지와 자동 병합의 규칙을 읽고 저장한다. 그사이 바뀌었으면 409, 틀렸으면 422, 빠졌으면 400이다")
    fun savesAutoMerge() {
        val url = "$BASE/${createProject().id.value}/auto-merge"
        val default: JsonNode = read(get(url))
        assertEquals("0 OFF MERGE 10 300", listOf("version", "mode", "mergeMethod", "maxFiles", "maxLines").joinToString(" ") { default[it].asString() })
        fun put(changes: String): MockHttpServletResponse =
            send(HttpMethod.PUT, url, """{"expectedVersion":0,"mergeMethod":"SQUASH","maxFiles":5,"maxLines":50,"protectedPaths":["docs"," "]$changes}""")

        assertEquals("422 ADE-060", answer(put(""","mode":"MERGE","reviewer":"nobody"""")))
        assertEquals("422 ADE-060", answer(put(""","mergeMethod":"REBASE"""")))
        assertEquals("400 ADE-066", answer(send(HttpMethod.PUT, url, "{}")))
        assertEquals("""{"version":1,"mode":"OFF","haltedReason":null,"goalOnly":false,"scope":"DOCUMENTS","reviewer":null,"mergeMethod":"SQUASH","maxFiles":5,"maxLines":50,"protectedPaths":["docs"],"decisionMaker":null}""", put("").contentAsString)
        assertEquals("409 ADE-056", answer(put("")))
        // 병합할 PR은 적었을 때만 바뀐다.
        listOf(""","goalOnly":true""" to true, "" to true, ""","goalOnly":false""" to false, "" to false).forEachIndexed { index, (changes, expected) ->
            assertEquals(expected, read(send(HttpMethod.PUT, url, """{"expectedVersion":${index + 1},"mergeMethod":"SQUASH","maxFiles":5,"maxLines":50,"protectedPaths":[]$changes}"""))["goalOnly"].asBoolean())
        }
        // 자동 병합 범위도 적었을 때만 바뀐다. 저장한 번호는 5번까지다.
        fun scope(version: Int, changes: String): MockHttpServletResponse = send(HttpMethod.PUT, url, """{"expectedVersion":$version,"mergeMethod":"SQUASH","maxFiles":5,"maxLines":50,"protectedPaths":[]$changes}""")
        assertEquals("422 ADE-060", answer(scope(5, ""","scope":"ALL"""")))
        listOf(""","scope":"SMALL_CHANGES"""" to "SMALL_CHANGES", "" to "SMALL_CHANGES", ""","scope":"DOCUMENTS"""" to "DOCUMENTS").forEachIndexed { index, (changes, expected) -> assertEquals(expected, read(scope(5 + index, changes))["scope"].asString()) }

        // 어디까지 맡을지만 바꿀 때는 지금의 version을 몰라도 된다. 리뷰할 에이전트가 비어 있으면 채운다. 규칙을 저장할 때 적지 않으면 그대로다.
        fun choose(body: String): MockHttpServletResponse = send(HttpMethod.PUT, "$url/mode", body)
        registerAgent.execute(testAgent())
        assertEquals("200 9 REVIEW merge-reviewer", choose("""{"mode":"REVIEW"}""").let { "${it.status} ${read(it)["version"].asInt()} ${read(it)["mode"].asString()} ${read(it)["reviewer"].asString()}" })
        assertEquals("REVIEW", read(scope(9, ""))["mode"].asString())
        assertEquals("REVIEW", read(get(url))["mode"].asString())
        // 병합까지 맡기며 최종 결정권자를 정한다. 적지 않으면 그대로고, 비우면 기본이다.
        assertEquals(listOf("MERGE lead", "MERGE lead", "MERGE null"), listOf(""","decisionMaker":"@lead"""", "", ""","decisionMaker":""""").map { read(choose("""{"mode":"MERGE"$it}""")).let { body -> "${body["mode"].asString()} ${body["decisionMaker"].let { name -> if (name.isNull) null else name.asString() }}" } })
        listOf("{}", """{"mode":"ALL"}""", """{"mode":"MERGE","decisionMaker":"a b"}""").forEach { assertEquals("422 ADE-060", answer(choose(it))) }

        val foreign = "$BASE/${createProject(ProjectState.READY, testProjects.viewer()).id.value}/auto-merge"
        assertEquals("404 ADE-055", answer(send(HttpMethod.PUT, "$foreign/mode", """{"mode":"REVIEW"}""")))
        assertEquals("""{"merged":0,"mergedByServer":0,"passedAfterMerge":0,"failedAfterMerge":0,"unknownAfterMerge":0,"held":[],"recent":[]}""", get("$url/results").contentAsString)
        listOf(foreign, "$foreign/results").forEach { assertEquals("404 ADE-055", answer(get(it))) }
    }

    @Test
    @DisplayName("보관한 프로젝트는 결정권자를 바꾸거나 PR 리뷰를 끌 수 있고, 지금보다 더 맡길 수는 없다")
    fun choosesModeOfArchived() {
        val project: Project = createProject(ProjectState.READY)
        val url = "$BASE/${project.id.value}/auto-merge/mode"
        registerAgent.execute(testAgent())
        assertEquals(200, send(HttpMethod.PUT, url, """{"mode":"REVIEW"}""").status)
        jdbcClient.sql("update project set state = 'ARCHIVED' where id = ?").param(project.id.value).update()
        assertEquals(
            listOf(200, 409, 200, 409),
            listOf("""{"mode":"REVIEW","decisionMaker":"lead"}""", """{"mode":"MERGE"}""", """{"mode":"OFF"}""", """{"mode":"REVIEW"}""").map { send(HttpMethod.PUT, url, it).status },
        )
    }

    @Test
    @DisplayName("이슈 자동 처리 설정을 읽고 저장한다. 켤 수 없거나 틀렸으면 422이고 이유를 알려 준다")
    fun savesIssueFlow() {
        val project: Project = createProject(ProjectState.READY)
        val url = "$BASE/${project.id.value}/issue-flow"
        fun put(body: String): MockHttpServletResponse = send(HttpMethod.PUT, url, body)
        assertEquals("""{"mode":"OFF","since":null}""", get(url).contentAsString)
        projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, agent = "nobody").id)
        assertTrue("에이전트(nobody)를 먼저 등록해야 합니다." in read(put("""{"mode":"TRIAGE"}"""))["detail"].asString())

        registerAgent.execute(testAgent())
        projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, agent = "kotlin-backend").id)
        val on: JsonNode = read(put("""{"mode":"TRIAGE"}"""))
        assertEquals("TRIAGE false", "${on["mode"].asString()} ${on["since"].isNull}")
        assertEquals(on, read(get(url)))
        val auto: JsonNode = read(put("""{"mode":"AUTO"}"""))
        assertEquals("AUTO ${on["since"].asString()}", "${auto["mode"].asString()} ${auto["since"].asString()}")
        assertEquals(on, read(put("""{"mode":"TRIAGE"}""")))
        listOf("{}", """{"mode":"ALL"}""").forEach { assertEquals("422 ADE-060", answer(put(it)), it) }
        assertEquals(on, read(get(url)))
        assertEquals("""{"mode":"OFF","since":null}""", put("""{"mode":"OFF"}""").contentAsString)

        val foreign = "$BASE/${createProject(ProjectState.READY, testProjects.viewer()).id.value}/issue-flow"
        assertEquals(listOf("404 ADE-055", "404 ADE-055"), listOf(get(foreign), send(HttpMethod.PUT, foreign, """{"mode":"TRIAGE"}""")).map { answer(it) })
    }

    @Test
    @DisplayName("통과하면 시작하라고 확인을 맡기면 활성화를 따로 부르지 않아도 된다")
    fun activatesAfterVerification() {
        val project = "/${createProject().id.value}"
        val revision: String = read(post("$project/revisions", SETTINGS))["revisionId"].asString()

        val verifying: MockHttpServletResponse = post("$project/verifications", """{"revisionId":"$revision","activate":true}""")
        runNextVerification.execute()

        assertEquals("202 true", "${verifying.status} ${read(verifying)["activate"]}")
        assertEquals("200 READY", describe(get("$BASE$project")))
    }

    @Test
    @DisplayName("없는 프로젝트와 남의 프로젝트는 모두 404다")
    fun hidesOthers() {
        val project: Project = createProject(ProjectState.READY, testProjects.viewer())
        val version = """{"expectedVersion":0}"""
        val requests: Map<String, String> = mapOf(
            "revisions" to SETTINGS, "verifications" to """{"revisionId":"rev_1"}""", "activate" to """{"revisionId":"rev_1","expectedVersion":0}""",
            "pause" to version, "resume" to version, "archive" to version, "restore" to "", "recheck" to "", "verifications/ver_1/cancel" to "",
        )

        for (id: String in listOf(project.id.value, "prj_none")) {
            assertEquals("404 ADE-055", answer(get("$BASE/$id")))
            assertEquals("404 ADE-055", answer(get("$BASE/$id/suggestion")))
            assertEquals("404 ADE-055", answer(get("$BASE/$id/verifications/ver_1")))
            requests.forEach { (path, body) -> assertEquals("404 ADE-055", answer(post("/$id/$path", body)), path) }
        }
        assertEquals("404 ADE-061", answer(get("/api/v1/installations/1/repositories")))
        assertEquals("READY", get(project).state.name)
    }

    @Test
    @DisplayName("설정이 틀렸으면 이유와 함께 422, 값이 빠졌으면 400, 등록할 수 없는 저장소는 422다")
    fun rejects() {
        val project = "/${createProject().id.value}"
        val refused: MockHttpServletResponse = post("$project/revisions", SETTINGS.replace("make test", " "))
        assertEquals("422 ADE-060", answer(refused))
        assertTrue(read(refused)["detail"].asString().startsWith("검증의 폴더는"), refused.contentAsString)
        assertEquals("422 ADE-060", answer(post("$project/revisions", SETTINGS.replace("{\"expectedVersion\"", "{\"setupProfile\":\"none\",\"expectedVersion\""))))
        snapshots.onTake = { throw TaskPreparationException("없다") }
        assertEquals("422 ADE-060", answer(post("$project/revisions", SETTINGS)))
        listOf("" to "{}", "$project/revisions" to "{}", "$project/verifications" to "{}", "$project/pause" to "{}").forEach { (path, body) ->
            assertEquals("400 ADE-066", answer(post(path, body)), path)
        }
        val notAdmin: GitHubRepository = addRepository(isAdmin = false)
        assertEquals("422 ADE-062", answer(post("", """{"installationId":${viewer.gitHubUserId},"githubRepoId":${notAdmin.id}}""")))
    }

    @Test
    @DisplayName("GitHub에 닿지 않으면 503이고 언제 다시 할지 알린다")
    fun tellsOutage() {
        gitHub.onAsk = { throw GitHubUnavailableException("secret") }

        val response: MockHttpServletResponse = get("/api/v1/installations")

        assertEquals("503 60", "${response.status} ${response.getHeader("Retry-After")}")
        assertTrue("secret" !in response.contentAsString)
    }

    private fun get(path: String): MockHttpServletResponse = send(HttpMethod.GET, path, "")

    private fun post(path: String, body: String): MockHttpServletResponse = send(HttpMethod.POST, "$BASE$path", body)

    private fun send(method: HttpMethod, path: String, body: String): MockHttpServletResponse =
        mvc.perform(request(method, path).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().response.apply { characterEncoding = "UTF-8" }

    private fun read(response: MockHttpServletResponse): JsonNode = json.readTree(response.contentAsString)

    private fun describe(response: MockHttpServletResponse): String = "${response.status} ${read(response)["state"]?.asString()}"

    private fun answer(response: MockHttpServletResponse): String = "${response.status} ${read(response)["code"]?.asString()}"

    companion object {
        private const val BASE = "/api/v1/projects"
        private const val SETTINGS = """{"expectedVersion":0,"baseBranch":"main","checks":[{"paths":["."],"command":"make test"}]}"""
    }
}
