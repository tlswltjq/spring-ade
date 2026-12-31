package com.ade.api.ui

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.AdeMode
import com.ade.domain.AutoMergeState
import com.ade.domain.DefaultAgents
import com.ade.domain.Goal
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalStatus
import com.ade.domain.InboxCounts
import com.ade.domain.InboxReader
import com.ade.domain.Mover
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.TaskId
import com.ade.domain.TaskTurn
import com.ade.domain.Turn
import com.ade.domain.Viewer
import com.ade.storage.ProjectRepository
import com.ade.storage.TurnRepository
import com.ade.testAgent
import com.ade.testAnalyst
import java.net.URI
import java.net.http.HttpRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 작업 하나가 누구 차례인지를 정한 것과, 그것을 읽는 화면들이 같은 말을 하는지.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, TestGoals::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class TurnTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val goals: TestGoals,
    @param:Autowired private val turnRepository: TurnRepository,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val inboxReader: InboxReader,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val client = PageClient(port)
    private lateinit var viewer: Viewer
    private var issue: Int = 0

    // 이름은 틀렸을 때 어느 것인지 알려 준다.
    private class Case(val name: String, val id: String, val turn: Turn)

    @AfterEach
    fun clean() {
        listOf("inquiry", "analysis_proposal", "analysis", "pull_request", "auto_merge", "project_auto_merge", "task_fix", "restored_task", "task_attempt", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        goals.clean()
    }

    @BeforeEach
    fun reset() {
        clean()
        // 같은 DB를 쓰는 다른 테스트가 기본 에이전트를 지웠을 수 있다.
        registerAgent.execute(testAgent())
        viewer = projects.viewer()
        login.viewer = viewer
    }

    @Test
    @DisplayName("상태를 모두 섞어도 작업마다 차례가 하나고, 메뉴, 첫 화면, 할 일, 카드의 수가 같다. 사람의 차례라고 말하는 작업은 모두 할 일에 있고 나머지는 없다")
    fun agreesEverywhere() {
        val manual: Project = projects.create(viewer)
        val auto: Project = projects.create(viewer).also { autoMerge(it) }
        val paused: Project = projects.create(viewer, ProjectState.PAUSED)
        val cases: List<Case> = manualCases(manual) + autoCases(auto) + goalCases() + pausedCases(paused) + agentCases() + outsideCases()
        assertEquals(emptySet<Turn>(), Turn.entries.toSet() - cases.map { it.turn }.toSet(), "모든 차례를 한 번씩은 본다")
        undecided("ana_1", manual)
        jdbcClient.sql("update project set blocked_reason = '설치를 지웠습니다.' where id = ?").param(projects.create(viewer, ProjectState.BLOCKED).id.value).update()
        // 세지 않는 것: 보관한 프로젝트, 다른 사람의 것, 옮기지 않은 기록.
        val archived: Project = projects.create(viewer, ProjectState.ARCHIVED)
        val foreign: Project = projects.create(projects.viewer())
        listOf(archived, foreign).forEach { project ->
            insert(project, "FAILED")
            question(project, insert(project, "ASKED"))
            pullRequest(insert(project, "PR_OPENED"))
            insert(project, "QUEUED", after = insert(project, "CANCELED"))
        }
        undecided("ana_2", archived)
        jdbcClient.sql("update task set project_id = null, revision_id = null where id = ?").param(insert(manual, "FAILED")).update()

        val turns: Map<TaskId, TaskTurn> = turnRepository.findAll(cases.map { TaskId(it.id) })
        cases.forEach { assertEquals(it.turn, turns.getValue(TaskId(it.id)).turn, it.name) }
        // 살아 있는 것만 훑어 센 것도 같다.
        val counts: InboxCounts = inboxReader.count(viewer.workspaceId)
        assertEquals(cases.filter { it.turn != Turn.ENDED }.groupingBy { it.turn }.eachCount().toSortedMap(), counts.turns.filterKeys { it != Turn.ENDED }.toSortedMap())
        assertEquals(cases.count { it.turn.mover == Mover.PERSON } + 2, counts.total)

        val inbox: Page = client.get("/ui/inbox")
        cases.forEach { case ->
            val page: Page = client.get("/ui/tasks/${case.id}")
            assertEquals(200, page.response.statusCode(), case.name)
            val badge: String? = Regex("id=\"turn\"[^>]*>([^<]*)<").find(page.html)?.groupValues?.get(1)
            assertEquals(case.turn.mover == Mover.PERSON, badge == "내 차례", "${case.name}: $badge")
            assertEquals(case.turn == Turn.ENDED, badge == null, case.name)
            assertEquals(case.turn.isWorking, badge != null && "할 일이 없습니다" in badge, "${case.name}: $badge")
            // 질문은 카드로 나온다.
            val listed: Boolean = "id=\"${case.id}\"" in inbox.html || "href=\"/ui/tasks/${case.id}\"" in inbox.html
            assertEquals(case.turn.mover == Mover.PERSON, listed, case.name)
        }

        val rows: Int = Regex("<td class=\"what\">").findAll(inbox.html).count() + Regex("<div class=\"question\"").findAll(inbox.html).count()
        assertEquals(counts.total, rows)
        val home: Page = client.get("/ui/projects")
        assertTrue("내 할 일 ${counts.total}건" in home.lines && "ADE 진행 중 ${counts.working}건" in home.lines && "대기 중 ${counts.waiting}건" in home.lines, home.text)
        assertTrue("할 일 ${counts.total}" in home.menu.map { it.first } && "할 일 ${counts.total}" in inbox.menu.map { it.first }, home.menu.toString())
        val cards: List<String> = home.lines.filter { it.startsWith("할 일 ") && "·" in it }
        assertEquals(counts.total, cards.sumOf { it.substringAfter("할 일 ").substringBefore("건").toInt() })
        // 카드의 이유를 더하면 그 카드의 수다.
        cards.forEach { card -> assertEquals(card.substringAfter("할 일 ").substringBefore("건").toInt(), card.substringAfter("· ").split(Regex(" ?, ")).sumOf { it.substringAfterLast(' ').toInt() }, card) }
        // 첫 화면의 위에 있는 작업은 아래에 없다. 작업의 상세에서 돌아올 줄이 하나여야 한다.
        listOf(home, inbox).forEach { page -> assertEquals(emptyMap<String, Int>(), Regex(" id=\"([^\"]+)\"").findAll(page.html).groupingBy { it.groupValues[1] }.eachCount().filterValues { it > 1 }) }
    }

    private fun manualCases(project: Project): List<Case> {
        fun case(name: String, turn: Turn, id: String) = Case(name, id, turn)
        val opened: String = insert(project, "PR_OPENED").also { pullRequest(it, ci = "PASSED") }
        val closed: String = insert(project, "PR_OPENED").also { pullRequest(it, state = "CLOSED") }
        val canceled: String = insert(project, "CANCELED")
        val stuck: String = insert(project, "QUEUED", after = canceled)
        val failed: String = insert(project, "FAILED")
        val replaced: String = insert(project, "FAILED", minutesAgo = 10)
        val replacing: String = insert(project, "RUNNING", issue = issue)
        // 새로 맡긴 것이 있어도 뒤의 작업이 옛것을 기다리면 옛것이 할 일이다.
        val left: String = insert(project, "FAILED", minutesAgo = 10)
        insert(project, "NO_CHANGES", issue = issue)
        val unconfirmed: String = unchanged(project, "EXPLAINED")
        val confirmed: String = unchanged(project, "UNCHECKED")
        return listOf(
            case("질문", Turn.ANSWER, insert(project, "ASKED").also { question(project, it) }),
            case("실패", Turn.RETRY, failed), case("실패한 선행 작업을 기다린다", Turn.STUCK, insert(project, "QUEUED", after = failed)),
            case("고치다 실패했고 PR은 열려 있다", Turn.RETRY, insert(project, "FAILED").also { pullRequest(it, ci = "FAILED") }),
            case("고치다 실패했지만 PR이 병합됐다", Turn.ENDED, insert(project, "FAILED").also { pullRequest(it, state = "MERGED") }),
            case("물었지만 PR이 병합됐다", Turn.ENDED, insert(project, "ASKED").also { question(project, it) }.also { pullRequest(it, state = "MERGED") }),
            case("실패한 뒤 같은 일을 새로 맡겼다", Turn.ENDED, replaced), case("새로 맡긴 작업", Turn.WORK, replacing),
            case("같은 일은 끝났지만 옛것을 기다리는 작업이 있다", Turn.BLOCKS, left), case("옛것을 기다린다", Turn.STUCK, insert(project, "QUEUED", after = left)),
            case("취소했고 기다리는 작업이 있다", Turn.BLOCKS, canceled), case("취소한 것을 기다린다", Turn.STUCK, stuck), case("그 뒤", Turn.STUCK, insert(project, "QUEUED", after = stuck)),
            case("PR을 닫았고 기다리는 작업이 있다", Turn.BLOCKS, closed), case("닫은 PR을 기다린다", Turn.STUCK, insert(project, "QUEUED", after = closed)),
            case("바꿀 것이 없는지 확인하지 못했고 기다리는 작업이 있다", Turn.CONFIRM, unconfirmed), case("확인을 기다린다", Turn.STUCK, insert(project, "QUEUED", after = unconfirmed)),
            case("확인하지 못했지만 기다리는 작업이 없다", Turn.ENDED, unchanged(project, "UNCONFIRMED")), case("확인했다", Turn.ENDED, confirmed), case("확인한 것의 뒤", Turn.QUEUE, insert(project, "QUEUED", after = confirmed)),
            case("취소", Turn.ENDED, insert(project, "CANCELED")), case("변경 없음", Turn.ENDED, insert(project, "NO_CHANGES")),
            case("병합됨", Turn.ENDED, insert(project, "PR_OPENED").also { pullRequest(it, state = "MERGED") }),
            case("병합한 뒤 기준 branch의 CI가 실패했다", Turn.BROKEN, insert(project, "PR_OPENED").also { pullRequest(it, state = "MERGED") }.also { broken(it, minutesAgo = 20) }),
            case("깨진 채로 더 병합했다", Turn.ENDED, insert(project, "PR_OPENED").also { pullRequest(it, state = "MERGED") }.also { broken(it, minutesAgo = 10) }),
            case("차례를 기다린다", Turn.QUEUE, insert(project, "QUEUED")), case("PR을 기다린다", Turn.AFTER, insert(project, "QUEUED", after = opened)),
            case("PR을 연다", Turn.WORK, insert(project, "PUSHED")),
            case("검토", Turn.REVIEW, opened), case("고치기를 취소했다", Turn.REVIEW, insert(project, "CANCELED").also { pullRequest(it) }),
            case("고치기를 취소했고 CI가 돈다", Turn.CHECK, insert(project, "CANCELED").also { pullRequest(it, ci = "RUNNING") }),
            case("CI가 돈다", Turn.CHECK, insert(project, "PR_OPENED").also { pullRequest(it, ci = "RUNNING") }),
            case("CI가 돌지만 충돌했다", Turn.CONFLICT, insert(project, "PR_OPENED").also { pullRequest(it, ci = "RUNNING", conflicted = true) }),
            case("CI 실패", Turn.CI, insert(project, "PR_OPENED").also { pullRequest(it, ci = "FAILED") }), case("CI 중단", Turn.CI, insert(project, "PR_OPENED").also { pullRequest(it, ci = "STOPPED") }),
        )
    }

    private fun autoCases(project: Project): List<Case> {
        fun opened(ci: String? = "PASSED", conflicted: Boolean = false, status: String? = null, reason: String = "이유", minutesAgo: Int = 0): String = insert(project, "PR_OPENED", minutesAgo = minutesAgo).also { task ->
            pullRequest(task, ci = ci, conflicted = conflicted, minutesAgo = minutesAgo)
            if (status != null) progress(task, status, reason, minutesAgo)
        }
        return listOf(
            Case("넘긴 PR", opened(status = "HELD"), Turn.HELD), Case("넘겼지만 CI가 다시 돈다", opened(ci = "RUNNING", status = "HELD"), Turn.CHECK),
            Case("충돌해 넘긴 PR은 한 건이다", opened(conflicted = true, status = "HELD"), Turn.CONFLICT), Case("충돌했고 아직 넘기기 전이다", opened(conflicted = true, status = "WAITING"), Turn.CONFLICT),
            Case("기준 branch의 CI 실패", opened(status = "ACTIVE", reason = AutoMergeState.BASE_FAILED), Turn.BASE),
            Case("읽지 못한다", opened(status = "WAITING", minutesAgo = 90), Turn.UNREAD), Case("한 번도 보지 못했다", opened(ci = null, minutesAgo = 90), Turn.UNREAD),
            Case("넘긴 지 오래됐다", opened(status = "HELD", minutesAgo = 90), Turn.HELD),
            Case("병합할 PR", opened(status = "WAITING"), Turn.MERGE), Case("막 연 PR", opened(ci = null), Turn.MERGE), Case("CI가 돈다", opened(ci = "RUNNING", status = "WAITING"), Turn.CHECK),
            Case("병합했지만 아직 열려 보인다", opened(status = "MERGED", minutesAgo = 90), Turn.ENDED), Case("자동 병합도 CI 실패는 사람이 본다", opened(ci = "FAILED", status = "WAITING"), Turn.CI),
        )
    }

    // 밖에서 연 PR. 충돌이나 CI의 실패는 올린 쪽이 고친다.
    private fun outsideCases(): List<Case> {
        fun projectOf(mode: String): Project = projects.create(viewer).also {
            autoMerge(it)
            jdbcClient.sql("update project_auto_merge set mode = ? where project_id = ?").params(mode, it.id.value).update()
        }
        val project: Project = projectOf("REVIEW")
        val merging: Project = projectOf("MERGE")
        fun opened(status: String?, ci: String? = "PASSED", conflicted: Boolean = false, minutesAgo: Int = 0, of: Project = project, task: String = "PR_OPENED", reason: String = "이유"): String = insert(of, task, minutesAgo = minutesAgo).also {
            jdbcClient.sql("update task set kind = 'REVIEW', agent_name = null where id = ?").param(it).update()
            pullRequest(it, ci = ci, conflicted = conflicted, minutesAgo = minutesAgo)
            if (status != null) progress(it, status, reason, minutesAgo)
        }
        val asked: String = opened("HELD", of = merging)
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, question, options, status, asked_at, decider) values ('TASK', ?, 'octo/x', ?, '병합할까요?', '[]', 'OPEN', utc_timestamp(6), 'octo')").params(asked, merging.id.value).update()
        return listOf(
            Case("병합할지 물었다", asked, Turn.ANSWER), Case("외부 PR을 곧 병합한다", opened("WAITING", of = merging, reason = AutoMergeState.MERGE_SOON), Turn.MERGE),
            Case("외부 PR이 차례를 기다린다", opened("WAITING", of = merging, reason = AutoMergeState.MERGE_NEXT), Turn.MERGE), Case("외부 PR에 기준 branch를 합친다", opened("ACTIVE", ci = "RUNNING", of = merging), Turn.MERGE),
            Case("외부 PR이 기준 branch를 기다린다", opened("ACTIVE", of = merging, reason = AutoMergeState.BASE_FAILED), Turn.BASE), Case("병합을 막았다고 알렸다", opened("HELD", of = merging), Turn.HELD),
            Case("외부 PR을 막 붙였다", opened(null, ci = null), Turn.CHECK), Case("외부 PR의 CI가 돈다", opened("WAITING", ci = "RUNNING"), Turn.CHECK),
            Case("올린 쪽이 CI를 고친다", opened("RETURNED", ci = "FAILED"), Turn.AUTHOR), Case("올린 쪽이 충돌을 푼다", opened("RETURNED", conflicted = true), Turn.AUTHOR),
            Case("판정했다", opened("HELD"), Turn.HELD), Case("리뷰를 취소했다", opened("HELD", task = "CANCELED"), Turn.HELD), Case("외부 PR을 읽지 못한다", opened("WAITING", minutesAgo = 90), Turn.UNREAD),
            Case("더는 맡지 않는다", opened("HELD", of = projectOf("OFF")), Turn.ENDED),
        )
    }

    private fun goalCases(): List<Case> {
        fun goalOf(status: GoalStatus): Pair<Project, Goal> = projects.create(viewer).also { autoMerge(it, goalOnly = true) }.let { it to goals.create(viewer, it, status, round = 1) }
        fun add(target: Pair<Project, Goal>, status: String, number: Int, after: String? = null, issueStatus: GoalIssueStatus = GoalIssueStatus.OPEN, minutesAgo: Int = 0): String = insert(target.first, status, after = after, minutesAgo = minutesAgo).also {
            jdbcClient.sql("update task set goal_id = ? where id = ?").params(target.second.id.value, it).update()
            goals.addIssue(target.second, number, taskId = it, status = issueStatus)
        }
        val active: Pair<Project, Goal> = goalOf(GoalStatus.ACTIVE)
        val limited: Pair<Project, Goal> = goalOf(GoalStatus.LIMITED)
        val stopped: Pair<Project, Goal> = goalOf(GoalStatus.STOPPED)
        val failed: String = add(active, "FAILED", 1)
        val paused: Pair<Project, Goal> = goalOf(GoalStatus.ACTIVE)
        // 목표 밖의 작업은 목표가 다시 시키지 않는다. 사람이 그 순서를 정했다.
        val outside: String = unchanged(active.first, "UNCONFIRMED")
        val waiting: String = add(active, "QUEUED", 18, after = outside)
        val canceled: String = insert(active.first, "CANCELED")
        // 사람이 PR을 닫았고, 목표가 뺀 이슈를 사람이 다시 맡겼다. 목표는 이번 회차의 것만 본다.
        val left: String = add(active, "PR_OPENED", 23, issueStatus = GoalIssueStatus.DROPPED).also { pullRequest(it, state = "CLOSED") }
        val again: String = add(active, "QUEUED", 24, after = left, issueStatus = GoalIssueStatus.DROPPED)
        val inside: String = unchanged(active.first, "UNCONFIRMED").also { jdbcClient.sql("update task set goal_id = ? where id = ?").params(active.second.id.value, it).update() }
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(paused.first.id.value).update()
        return listOf(
            Case("목표가 다시 시킨다", failed, Turn.GOAL),
            Case("목표 밖의 작업이 확인되지 않아 목표의 작업이 멈췄다", outside, Turn.CONFIRM), Case("목표 밖의 것을 기다린다", waiting, Turn.STUCK), Case("그 뒤의 것", add(active, "QUEUED", 19, after = waiting), Turn.STUCK),
            Case("목표 밖의 작업을 취소해 목표의 작업이 멈췄다", canceled, Turn.BLOCKS), Case("취소한 것을 기다린다", add(active, "QUEUED", 20, after = canceled), Turn.STUCK),
            Case("목표가 뺀 이슈의 닫은 PR", left, Turn.BLOCKS), Case("뺀 이슈를 다시 맡긴 것이 닫은 PR을 기다린다", again, Turn.STUCK), Case("뺀 이슈를 거쳐 기다린다", add(active, "QUEUED", 25, after = again), Turn.STUCK),
            Case("목표의 작업이 확인되지 않았다", inside, Turn.ENDED), Case("목표가 다시 정한다", add(active, "QUEUED", 21, after = inside), Turn.GOAL),
            Case("목표의 선행 작업이 멈췄다", add(active, "QUEUED", 2, after = failed), Turn.GOAL),
            // 하나라도 목표가 풀지 못하는 것이면 사람이 풀어야 한다.
            Case("목표의 것과 목표 밖의 것이 함께 멈췄다", add(active, "QUEUED", 22, after = failed).also { jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params(it, canceled).update() }, Turn.STUCK),
            Case("멈춘 프로젝트의 목표", add(paused, "FAILED", 1), Turn.PAUSED), Case("목표가 뺀 이슈", add(active, "FAILED", 3, issueStatus = GoalIssueStatus.DROPPED), Turn.ENDED),
            Case("목표의 PR", add(active, "PR_OPENED", 4).also { pullRequest(it, ci = "PASSED") }, Turn.MERGE),
            Case("목표의 PR의 충돌은 ADE가 푼다", add(active, "PR_OPENED", 5).also { pullRequest(it, conflicted = true) }, Turn.MERGE),
            Case("ADE가 풀지 못한 충돌", add(active, "PR_OPENED", 6).also { pullRequest(it, conflicted = true) }.also { progress(it, "HELD") }, Turn.CONFLICT),
            Case("앞의 PR을 기다렸다 ADE가 풀 충돌", add(active, "PR_OPENED", 16).also { pullRequest(it, ci = "STOPPED", conflicted = true) }.also { progress(it, "WAITING", AutoMergeState.CONFLICT_WAITING) }, Turn.MERGE),
            Case("앞의 PR을 기다린 채 한 시간 넘게 읽지 못했다", add(active, "PR_OPENED", 17, minutesAgo = 90).also { pullRequest(it, conflicted = true, minutesAgo = 90) }.also { progress(it, "WAITING", AutoMergeState.CONFLICT_WAITING, minutesAgo = 90) }, Turn.UNREAD),
            Case("목표의 PR만 병합해도 다른 PR을 리뷰한다", insert(active.first, "PR_OPENED").also { pullRequest(it, ci = "PASSED") }, Turn.MERGE),
            Case("리뷰한 뒤에는 사람이 본다", insert(active.first, "PR_OPENED").also { pullRequest(it, ci = "PASSED") }.also { progress(it, "HELD") }, Turn.HELD),
            Case("상한에 닿은 목표의 작업", add(limited, "QUEUED", 1), Turn.LIMIT), Case("상한에 닿은 목표의 PR", add(limited, "PR_OPENED", 2).also { pullRequest(it, ci = "PASSED") }, Turn.LIMIT),
            Case("멈춘 목표에 PR이 남았다", add(stopped, "FAILED", 1).also { pullRequest(it) }, Turn.RETRY), Case("멈춘 목표의 실패", add(stopped, "FAILED", 2), Turn.ENDED),
        )
    }

    // 프로젝트의 설정에 적은 기본 에이전트가 맡을 작업.
    private fun agentCases(): List<Case> {
        registerAgent.execute(testAnalyst())
        registerAgent.execute(testAgent(name = "reader", allowedTools = listOf("Read")))
        fun projectOf(agent: String?): Project = projects.create(viewer).also { project ->
            if (agent != null) jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(projects.addRevision(project, agent).id.value, project.id.value).update()
        }.let { checkNotNull(projectRepository.find(it.id)) }
        val missing: Project = projectOf("nobody")
        fun waiting(): String = insert(missing, "QUEUED")
        fun attempted(status: String, rejected: Boolean): String = waiting().also { task ->
            jdbcClient.sql("insert into task_attempt (id, task_id, attempt_number, status, rejected, agent_name, executor, model, resource_name, billing, started_at, finished_at) values (?, ?, 1, ?, ?, 'kotlin-backend', 'CLAUDE_CLI', 'm', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6), utc_timestamp(6))")
                .params("att_${task.takeLast(32)}", task, status, rejected).update()
        }
        val review: String = insert(projectOf(null), "QUEUED").also { task ->
            pullRequest(task, ci = "PASSED")
            jdbcClient.sql("update task set fix_number = 1 where id = ?").param(task).update()
            jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, reviewer, created_at) values (?, 1, 'MERGE_REVIEW', 'c1', 'nobody', utc_timestamp(6))").param(task).update()
        }
        return listOf(
            Case("맡을 에이전트를 등록하지 않았다", waiting(), Turn.AGENT), Case("작업을 맡지 않는 실행기다", insert(projectOf("analyst"), "QUEUED"), Turn.AGENT),
            Case("병합 전에 리뷰할 에이전트를 등록하지 않았다", review, Turn.AGENT), Case("에이전트가 실패해 처음부터 다시 한다", attempted("INTERRUPTED", rejected = false), Turn.AGENT),
            // 맡긴 에이전트가 적혀 있으면 프로젝트의 설정은 보지 않는다.
            Case("등록한 에이전트에 맡겼다", waiting().also { jdbcClient.sql("update task set agent_name = 'kotlin-backend' where id = ?").param(it).update() }, Turn.QUEUE),
            Case("코드를 고칠 도구가 없으면 꺼낼 때 실패한다", insert(projectOf("reader"), "QUEUED"), Turn.QUEUE),
            Case("에이전트가 끝나 검증부터 한다", attempted("SUCCEEDED", rejected = false), Turn.QUEUE), Case("고친 것을 쓸 수 없다", attempted("SUCCEEDED", rejected = true), Turn.AGENT),
            Case("백업에서 되살려 PR부터 찾는다", waiting().also { jdbcClient.sql("insert into restored_task (task_id) values (?)").param(it).update() }, Turn.QUEUE),
        )
    }

    @Test
    @DisplayName("맡을 에이전트가 없는 작업은 할 일에서 다시 시도가 아니라 에이전트를 추가하거나 취소하게 한다. 등록하면 할 일에서 사라진다")
    fun asksForMissingAgent() {
        val project: Project = projects.create(viewer)
        val task: String = insert(project, "QUEUED")
        jdbcClient.sql("update project_revision set agent = 'late-agent' where id = ?").param(project.activeRevisionId?.value).update()

        val inbox: Page = client.get("/ui/inbox")
        assertEquals("/ui/agents/new", inbox.href("$task-agent"))
        assertFalse("id=\"$task-retry\"" in inbox.html)
        val reason = "맡을 에이전트(late-agent)가 등록되어 있지 않습니다. 등록하면 시작합니다."
        assertTrue("에이전트 없음" in inbox.text && reason in inbox.text, inbox.text)
        val home: Page = client.get("/ui/projects")
        assertTrue("내 할 일 1건" in home.lines && "대기 중 0건" in home.lines && home.lines.any { it.endsWith("에이전트 없음 1") }, home.text)
        assertTrue("맡을 에이전트가 없어 시작하지 못한 작업이 1개 있습니다." in client.get("/ui/projects/${project.id.value}").text)
        client.get("/ui/tasks/$task").let { assertTrue("내 차례" in it.lines && reason in it.text && "지금 할 일은 없습니다" !in it.text, it.text) }

        // 분석만 하는 에이전트는 등록되어 있다. 실행기는 바꿀 수 없어 등록하라고 하지 않는다.
        registerAgent.execute(testAnalyst())
        jdbcClient.sql("update project_revision set agent = 'analyst' where id = ?").param(project.activeRevisionId?.value).update()
        listOf("/ui/inbox", "/ui/tasks/$task").map { client.get(it).text }.forEach {
            assertTrue("맡을 에이전트(analyst)가 분석만 하는 에이전트라 작업을 맡지 못합니다. 기본 에이전트를 작업을 맡는 것으로 바꾸면 시작합니다." in it && "등록되어 있지 않습니다" !in it, it)
        }
        assertTrue("기본 에이전트를 바꾸거나 작업을 취소해 주세요" in client.get("/ui/projects").text)
        jdbcClient.sql("update project_revision set agent = 'late-agent' where id = ?").param(project.activeRevisionId?.value).update()

        registerAgent.execute(testAgent(name = "late-agent"))
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)
        assertTrue("대기 중 1건" in client.get("/ui/projects").lines)

        jdbcClient.sql("update project_revision set agent = 'nobody' where id = ?").param(project.activeRevisionId?.value).update()
        assertEquals(302, client.send(PageForm(client.get("/ui/inbox"), "$task-cancel").request(port)).response.statusCode())
        assertEquals(1, count("CANCELED"))
    }

    @Test
    @DisplayName("설정에 적은 저장소를 쓰는 서버에서는 저장소마다의 기본 에이전트를 먼저 본다. 기본 에이전트가 없으면 맡을 에이전트가 없는 것이다")
    fun readsDefaultAgentOfSettings() {
        fun turnsOf(defaults: DefaultAgents): List<Turn> {
            val ids: List<TaskId> = listOf("octo/api", "octo/web").map { repo ->
                TaskId("tsk_${repo.takeLast(3)}").also {
                    jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, ?, 1, 'main', 'QUEUED', now(6), now(6)) on duplicate key update status = 'QUEUED'").params(it.value, repo).update()
                }
            }
            return TurnRepository(jdbcClient, AdeMode.LOCAL, defaults).findAll(ids).let { found -> ids.map { found.getValue(it).turn } }
        }
        assertEquals(listOf(Turn.QUEUE, Turn.AGENT), turnsOf(DefaultAgents("kotlin-backend", null, mapOf("octo/web" to "it's"))))
        assertEquals(listOf(Turn.AGENT, Turn.QUEUE), turnsOf(DefaultAgents(null, null, mapOf("octo/web" to "kotlin-backend"))))
        assertEquals(listOf(Turn.AGENT, Turn.AGENT), turnsOf(DefaultAgents(null, null)))
    }

    private fun pausedCases(project: Project): List<Case> = listOf(
        Case("멈춘 프로젝트의 대기", insert(project, "QUEUED"), Turn.PAUSED), Case("멈춘 프로젝트의 PR", insert(project, "PR_OPENED").also { pullRequest(it) }, Turn.PAUSED),
        Case("멈춘 프로젝트도 하던 일은 끝낸다", insert(project, "RUNNING"), Turn.WORK), Case("멈춘 프로젝트의 push", insert(project, "PUSHED"), Turn.WORK),
        Case("멈춘 프로젝트의 실패", insert(project, "FAILED"), Turn.RETRY),
    )

    @Test
    @DisplayName("앞의 작업 하나가 취소되면 뒤가 열이어도 할 일은 하나고, 한 번에 취소하거나 앞의 작업을 다시 맡겨 푼다. 남의 것은 취소하지 못한다")
    fun countsCauseOnce() {
        val project: Project = projects.create(viewer)
        val cause: String = insert(project, "RUNNING")
        val waiting: List<String> = (1..4).map { insert(project, "QUEUED", after = cause) }
        val behind: List<String> = (1..6).map { insert(project, "QUEUED", after = waiting[it % 4]) }
        val before: Page = client.get("/ui/projects")
        assertTrue("내 할 일 0건" in before.lines && "ADE 진행 중 1건" in before.lines && "대기 중 10건" in before.lines, before.text)

        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(cause).update()
        val home: Page = client.get("/ui/projects")
        assertTrue("내 할 일 1건" in home.lines && "대기 중 10건" in home.lines && home.lines.any { it.startsWith("취소한 작업을 다시 시도하거나") }, home.text)
        val inbox: Page = client.get("/ui/inbox")
        assertEquals(1, Regex("<td class=\"what\">").findAll(inbox.html).count())
        assertTrue("이 작업 때문에 10개가 시작하지 못합니다" in inbox.text, inbox.text)
        val detail: Page = client.get("/ui/tasks/$cause")
        assertTrue("이 작업 때문에 10개가 시작하지 못합니다." in detail.lines && "기다리는 작업 10개 취소" in detail.text, detail.text)
        val stuck: Page = client.get("/ui/tasks/${behind.first()}")
        assertTrue("선행 작업을 기다리는 중" in stuck.text && stuck.href("stopped-by") == "/ui/tasks/$cause", stuck.text)

        login.viewer = projects.viewer()
        assertEquals(404, client.send(PageForm(detail, "cancel-blocked").request(port)).response.statusCode())
        login.viewer = viewer
        assertEquals(10, count("QUEUED"))

        // 화면을 연 뒤에 앞의 작업을 다시 맡겼으면 취소하지 않는다.
        client.send(PageForm(detail, "retry").request(port))
        client.send(PageForm(detail, "cancel-blocked").request(port))
        assertEquals(11, count("QUEUED"))
        assertTrue("내 할 일 0건" in client.get("/ui/projects").lines)

        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(cause).update()
        repeat(2) { assertEquals(302, client.send(PageForm(inbox, "$cause-cancel-blocked").request(port)).response.statusCode()) }
        assertEquals(11, count("CANCELED"))
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)
    }

    @Test
    @DisplayName("막혔거나 접근을 잃은 프로젝트의 멈춘 작업에는 거절될 다시 시도를 보여 주지 않는다. 할 수 있는 것과 프로젝트를 풀 길만 말한다")
    fun hidesRefusedRetry() {
        val blocked: Project = projects.create(viewer, ProjectState.BLOCKED)
        val lost: Project = projects.create(viewer)
        jdbcClient.sql("update github_repository set has_access = false where id = ?").param(lost.repository.id).update()
        listOf(blocked, lost).forEach { project ->
            val failed: String = insert(project, "FAILED")
            val canceled: String = insert(project, "CANCELED").also { insert(project, "QUEUED", after = it) }
            val closed: String = insert(project, "PR_OPENED").also { pullRequest(it, state = "CLOSED") }.also { insert(project, "QUEUED", after = it) }
            val inbox: Page = client.get("/ui/inbox")
            listOf(failed, canceled).forEach { assertFalse("id=\"$it-retry\"" in inbox.html || "id=\"retry\"" in client.get("/ui/tasks/$it").html, project.state.name) }
            assertFalse("id=\"$closed-reassign\"" in inbox.html || "id=\"reassign\"" in client.get("/ui/tasks/$closed").html)
            assertTrue("id=\"$failed-dismiss\"" in inbox.html && "id=\"$canceled-cancel-blocked\"" in inbox.html && "id=\"$closed-cancel-blocked\"" in inbox.html)
        }
        val home: Page = client.get("/ui/projects")
        assertTrue(home.lines.any { it.startsWith("프로젝트를 다시 쓸 수 있게 하거나") } && "다시 시도" !in home.text, home.text)
    }

    @Test
    @DisplayName("새로 맡긴 일이 끝난 옛 실패를 뒤의 작업이 기다리면, 그만두기가 아니라 다시 시도나 뒤의 작업의 취소를 말한다")
    fun asksToUnblockReplacedFailure() {
        val project: Project = projects.create(viewer)
        val left: String = insert(project, "FAILED", minutesAgo = 10)
        insert(project, "NO_CHANGES", issue = issue)
        insert(project, "QUEUED", after = left)
        val home: Page = client.get("/ui/projects")
        assertTrue(home.lines.any { it.startsWith("실패한 작업을 다시 시도하거나 기다리는 작업을 취소해 주세요") }, home.text)
        assertFalse("id=\"$left-dismiss\"" in client.get("/ui/inbox").html)
    }

    @Test
    @DisplayName("멈춘 작업이 다른 멈춘 작업을 기다려도 그 뒤의 작업은 한 번만 센다")
    fun countsStuckOnce() {
        val project: Project = projects.create(viewer)
        val middle: String = insert(project, "QUEUED", after = insert(project, "CANCELED")).also { pullRequest(it, state = "CLOSED") }
        val behind: String = insert(project, "QUEUED", after = middle)
        insert(project, "QUEUED", after = behind)
        val counts: InboxCounts = inboxReader.count(viewer.workspaceId)
        assertEquals(2, counts.turns[Turn.STUCK])
        assertEquals(2, turnRepository.findAll(listOf(TaskId(middle))).getValue(TaskId(middle)).blocking)
        assertEquals(1, Regex("id=\"$behind\"").findAll(client.get("/ui/projects").html).count())
    }

    @Test
    @DisplayName("갈라졌다 다시 만나는 작업은 한 번만 센다. 멈춘 것이 여럿이면 저마다 그 작업을 막고 있다고 센다")
    fun countsSeveralPriorsOnce() {
        val project: Project = projects.create(viewer)
        fun wait(task: String, prior: String) = jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params(task, prior).update()
        fun blocking(task: String): Int = turnRepository.findAll(listOf(TaskId(task))).getValue(TaskId(task)).blocking
        val root: String = insert(project, "CANCELED")
        val left: String = insert(project, "QUEUED", after = root)
        val right: String = insert(project, "QUEUED", after = root)
        val bottom: String = insert(project, "QUEUED", after = left).also { wait(it, right) }
        assertEquals(3, blocking(root))
        assertEquals(3, inboxReader.count(viewer.workspaceId).turns[Turn.STUCK])
        assertEquals(1, Regex("id=\"$bottom\"").findAll(client.get("/ui/projects").html).count())

        val other: String = insert(project, "FAILED")
        wait(bottom, other)
        assertEquals("3 1", "${blocking(root)} ${blocking(other)}")
        assertEquals(3, inboxReader.count(viewer.workspaceId).turns[Turn.STUCK])
        assertEquals(setOf(root, other), listOf(root, other).filter { TaskId(bottom) in turnRepository.findBlockedBy(TaskId(it)) }.toSet())

        // 하나를 풀어도 다른 하나 때문에 여전히 멈춰 있다.
        jdbcClient.sql("update task set status = 'NO_CHANGES' where id = ?").param(root).update()
        assertEquals("0 1", "${blocking(root)} ${blocking(other)}")
        assertEquals(1, inboxReader.count(viewer.workspaceId).turns[Turn.STUCK])
        jdbcClient.sql("update task set status = 'NO_CHANGES' where id = ?").param(other).update()
        assertEquals(Turn.AFTER, turnRepository.findAll(listOf(TaskId(bottom))).getValue(TaskId(bottom)).turn)
    }

    @Test
    @DisplayName("닫은 PR을 기다리는 작업이 있으면 PR을 다시 열거나 새로 맡기는 길을 보여 준다. 나눠 맡긴 작업이면 새로 맡기는 길은 없다")
    fun leadsFromClosedPullRequest() {
        val project: Project = projects.create(viewer)
        val closed: String = insert(project, "PR_OPENED").also { pullRequest(it, state = "CLOSED") }
        insert(project, "QUEUED", after = closed)
        val detail: Page = client.get("/ui/tasks/$closed")
        assertTrue("PR을 닫아 기다리는 작업이 멈췄습니다" in detail.lines && "id=\"retry\"" !in detail.html, detail.text)
        assertEquals("/ui/projects/${project.id.value}/issues/${issue - 1}", detail.href("reassign"))
        val inbox: Page = client.get("/ui/inbox")
        assertEquals(detail.href("reassign"), inbox.href("$closed-reassign"))
        assertTrue("$closed-pr" in inbox.html && "$closed-retry" !in inbox.html)
        jdbcClient.sql("update task set scope = 'api' where id = ?").param(closed).update()
        assertFalse("$closed-reassign" in client.get("/ui/inbox").html || "id=\"reassign\"" in client.get("/ui/tasks/$closed").html)
    }

    @Test
    @DisplayName("카드는 PR 하나를 넘긴 것과 자동 병합이 멈춘 것을 나눠 말한다. 충돌해 넘긴 PR은 이유를 한 번만 센다")
    fun tellsAutoMergeApart() {
        val project: Project = projects.create(viewer)
        fun card(): String = client.get("/ui/projects").lines.single { "자동 병합 " in it || "PR을 " in it && it.startsWith("마지막 활동") }.substringAfter("방금 ")
        val task: String = insert(project, "PR_OPENED").also { pullRequest(it, ci = "PASSED") }
        assertEquals("PR을 리뷰하지 않음", card())
        autoMerge(project)
        assertEquals("자동 병합 켜짐", card())
        jdbcClient.sql("update pull_request set conflicted = true").update()
        progress(task, "HELD")
        assertEquals("자동 병합 켜짐 · PR 1건은 직접 확인", card())
        // 자동으로 검토하는 PR은 열린 PR이지만 할 일이 아니다.
        pullRequest(insert(project, "PR_OPENED"), ci = "PASSED")
        val home: Page = client.get("/ui/projects")
        assertTrue("할 일 1건 · 충돌 1" in home.lines && "ADE 진행 중 1건" in home.lines && "검토 중 2" in home.lines, home.text)
        assertTrue(home.lines.any { it.startsWith("충돌을 어떻게 풀지 정해 주세요") })
        jdbcClient.sql("update pull_request set conflicted = false").update()
        jdbcClient.sql("update auto_merge set status = 'ACTIVE', reason = ?").param(AutoMergeState.BASE_FAILED).update()
        assertEquals("자동 병합 멈춤 · 기준 브랜치의 CI 실패", card())
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = '병합한 뒤 CI가 실패했습니다.'").update()
        assertEquals("자동 병합 멈춤", card())
        // 밖에서 연 PR이어도 같다.
        jdbcClient.sql("update project_auto_merge set mode = 'MERGE', halted_reason = null").update()
        jdbcClient.sql("update task set kind = 'REVIEW' where id = ?").param(task).update()
        assertEquals("자동 병합 멈춤 · 기준 브랜치의 CI 실패", card())
        jdbcClient.sql("update auto_merge set status = 'HELD'").update()
        assertEquals("자동 병합 켜짐 · PR 1건은 직접 확인", card())
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW'").update()
        assertEquals("PR을 판정만 함 · PR 1건은 직접 확인", card())
        jdbcClient.sql("update project_auto_merge set mode = 'OFF'").update()
        assertEquals("PR을 리뷰하지 않음", card())
    }

    @Test
    @DisplayName("충돌한 할 일은 첫 화면과 할 일에서 바로 비교로 가고, 비교와 작업 상세를 오가도 처음 떠난 줄로 돌아온다")
    fun returnsFromConflict() {
        val task: String = insert(projects.create(viewer), "PR_OPENED").also { pullRequest(it, conflicted = true) }
        val conflict = "/ui/tasks/$task/conflict"
        // 누른 link를 떠난 화면과 함께 열면 돌아갈 곳을 적은 주소로 옮겨 준다.
        fun open(path: String, from: String): Page {
            val moved: Page = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Referer", "http://127.0.0.1:$port$from"))
            return client.get(moved.response.headers().firstValue("Location").orElseThrow().substringAfter(":$port"))
        }
        listOf("/ui/projects" to task, "/ui/inbox" to "$task-compare").forEach { (from, link) ->
            assertEquals(conflict, client.get(from).href(link))
            val compared: Page = open(conflict, from)
            assertEquals("$from#$task", compared.href("back"))
            val detail: Page = client.get(compared.href("task"))
            assertEquals("$from#$task", detail.href("back"))
            assertEquals("$from#$task", client.get(detail.href("compare")).href("back"))
        }
        // 충돌이 풀리면 비교로 가는 link가 없다.
        jdbcClient.sql("update pull_request set conflicted = false").update()
        assertFalse("/conflict" in client.get("/ui/projects").html + client.get("/ui/inbox").html + client.get("/ui/tasks/$task").html)
    }

    private fun insert(project: Project, status: String, after: String? = null, minutesAgo: Int = 0, issue: Int = ++this.issue): String = projects.insertTask(project, status, issue).also {
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval :ago minute where id = :id").param("ago", minutesAgo).param("id", it).update()
        if (after != null) jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params(it, after).update()
    }

    private fun unchanged(project: Project, result: String): String = insert(project, "NO_CHANGES").also {
        jdbcClient.sql("update task set no_change_result = ?, no_change_note = '이유' where id = ?").params(result, it).update()
    }

    private fun pullRequest(task: String, state: String = "OPEN", ci: String? = null, conflicted: Boolean = false, minutesAgo: Int = 0) {
        jdbcClient.sql(
            "insert into pull_request (task_id, pr_number, state, ci_status, conflicted, person_commits, opened_at, ended_at) values (?, ?, ?, ?, ?, 0, utc_timestamp(6) - interval ? minute, if(? = 'OPEN', null, utc_timestamp(6)))",
        ).params(listOf(task, 1000 + issue, state, ci, conflicted, minutesAgo, state)).update()
    }

    private fun broken(task: String, minutesAgo: Int) {
        jdbcClient.sql("update pull_request set after_status = 'FAILED', after_since = utc_timestamp(6) - interval ? minute, after_next_check_at = utc_timestamp(6) where task_id = ?").params(minutesAgo, task).update()
    }

    private fun autoMerge(project: Project, goalOnly: Boolean = false) {
        jdbcClient.sql(
            "insert into project_auto_merge (project_id, mode, goal_only, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', ?, 'merge-reviewer', 'MERGE', 10, 300, '', 1, utc_timestamp(6))",
        ).params(project.id.value, goalOnly).update()
    }

    private fun progress(task: String, status: String, reason: String = "이유", minutesAgo: Int = 0) {
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'c', utc_timestamp(6), ?, 1, utc_timestamp(6) - interval ? minute)")
            .params(listOf(task, status, reason, minutesAgo)).update()
    }

    private fun question(project: Project, task: String) {
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, options, status, asked_at) values ('TASK', ?, ?, ?, 1, '무엇으로 할까요?', '[]', 'OPEN', utc_timestamp(6))")
            .params(task, project.repository.name, project.id.value).update()
    }

    private fun undecided(id: String, project: Project) {
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values (?, ?, ?, 7, 'analyst', 'SUCCEEDED', utc_timestamp(6))").params(id, project.repository.name, project.id.value).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values (?, 1, '고친다', '이유', '[]')").param(id).update()
    }

    private fun count(status: String): Int = jdbcClient.sql("select count(*) from task where status = ?").param(status).query(Int::class.java).single()
}
