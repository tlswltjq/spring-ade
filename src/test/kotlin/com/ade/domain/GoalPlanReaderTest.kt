package com.ade.domain

import com.ade.FakeRepositorySnapshots
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class GoalPlanReaderTest {
    private val snapshots = FakeRepositorySnapshots().apply {
        files["src/Login.kt"] = "class Login {\n}\n"
        files["docs/a guide.md"] = "guide"
    }
    private val reader = GoalPlanReader(snapshots, JsonMapper.builder().build())
    private val first = GoalPlanTerms(emptyList(), canWriteRequirements = true, issuesLeft = 20)
    private val later = GoalPlanTerms(listOf("이유를 보여 준다", "기록한다"), canWriteRequirements = false, issuesLeft = 20)

    @Test
    @DisplayName("첫 바퀴의 요구 사항과 이슈, 이슈의 순서를 읽는다")
    fun readsIssues() {
        val plan: GoalPlan.Issues = read(
            """{"requirements": [" 이유를 보여 준다 ", "기록한다"], "summary": "아직 없다", "outcome": "ISSUES",
                "findings": [{"requirement": 2, "met": false}, {"requirement": 1, "met": true, "evidence": ["src/Login.kt:1 있다"]}],
                "issues": [{"title": "하나", "body": "본문", "doneWhen": ["c"]}, {"title": "둘", "body": "본문\n둘", "doneWhen": ["c"], "after": 1}, {"title": "셋", "body": "본문", "doneWhen": ["c"], "after": null}, {"title": "넷", "body": "본문", "doneWhen": ["c"], "after": [3, 1, 3]}]}""",
            first,
        ) as GoalPlan.Issues

        assertEquals(listOf("이유를 보여 준다", "기록한다"), plan.requirements)
        assertEquals(listOf(GoalFinding(1, true, listOf("src/Login.kt:1 있다")), GoalFinding(2, false, emptyList())), plan.findings)
        assertEquals(listOf("하나 []", "둘 [1]", "셋 []", "넷 [3, 1]"), plan.issues.map { "${it.title} ${it.after}" })
        assertEquals("본문\n\n## 완료 조건\n\n- c", plan.issues.first().body)
    }

    @Test
    @DisplayName("code block이나 앞뒤의 글이 있어도 온전한 객체 가운데 마지막 것을 읽는다")
    fun findsLastObject() {
        val draft: String = issues("초안")
        val answer: String = issues("답 } { \\\" 끝")
        listOf(answer, "```json\n$answer\n```", "먼저 이렇게 생각했다.\n$draft\n고쳤다. fun x() { return }\n$answer\n`{}`과 {이것}은 코드다. {\"a\": ").forEach {
            assertEquals("답 } { \" 끝", read(it, first).summary, it)
        }
        // 끝이 잘린 답의 앞에 있는 초안을 답으로 치지 않는다.
        malformed("outcome", "$draft\n${answer.dropLast(1)}", first)
        listOf(null, "", "다 했다", "{".repeat(100_000), "[1]").forEach { malformed("JSON 객체가 없습니다", it, first) }
    }

    @Test
    @DisplayName("끝났다고 하려면 요구 사항마다 저장소에 있는 파일을 근거로 대야 한다")
    fun requiresEvidence() {
        listOf("src/Login.kt", "src/Login.kt:2 있다", "`src/Login.kt:1-2`: 있다", "docs/a guide.md 있다", "src/Login.kt, 있다", "./src/Login.kt:2에서 확인한다").forEach { place ->
            val plan: GoalPlan = read(done("$place"), later)
            assertTrue(plan is GoalPlan.Done, place)
            assertEquals(listOf(place), plan.findings.first().evidence)
            assertEquals(emptyList<String>(), plan.requirements)
        }
        listOf("/etc/passwd", "../src/Login.kt", "src/../src/Login.kt", "src", "src/None.kt 있다", "src/Login.kt:99 있다", "src/Login.kt:0", "잘 된다").forEach {
            malformed("1번 요구 사항을 채웠다는 근거", done(it), later)
        }
        // 있는 것이 하나라도 있으면 되고, 없는 곳은 남기지 않는다.
        assertEquals(listOf("src/Login.kt"), read(done("src/None.kt\", \"src/Login.kt"), later).findings.first().evidence)
        malformed("2번 요구 사항을 채우지 못했다", """{"summary": "s", "outcome": "DONE", "findings": [{"requirement": 1, "met": true, "evidence": ["src/Login.kt"]}, {"requirement": 2, "met": false}]}""", later)
        malformed("findings가 없습니다", """{"requirements": ["a"], "summary": "s", "outcome": "DONE"}""", first)
    }

    @Test
    @DisplayName("요구 사항은 첫 바퀴에 꼭 적고, 그 뒤에는 사람이 답했을 때만 다시 적는다. 평가는 요구 사항마다 꼭 하나다")
    fun fixesRequirements() {
        malformed("requirements는 1개부터", issues("s").replace("\"요구\"", ""), first)
        malformed("requirements는 1개부터", issues("s").replace("\"요구\"", (1..21).joinToString { "\"$it\"" }), first)
        malformed("requirements의 1번에 글이 없습니다", issues("s").replace("\"요구\"", "\" \""), first)

        val rewritten: String = done("src/Login.kt").replaceFirst("{", """{"requirements": ["하나", "둘"], """)
        assertEquals(emptyList<String>(), read(rewritten, later).requirements)
        val answered = GoalPlanTerms(later.requirements, canWriteRequirements = true, issuesLeft = 20)
        assertEquals(listOf("하나", "둘"), read(rewritten, answered).requirements)
        assertEquals(emptyList<String>(), read(done("src/Login.kt"), answered).requirements)
        // 새로 적은 것에 맞춰 평가해야 한다.
        malformed("요구 사항 1개마다", rewritten.replace(", \"둘\"", ""), answered)

        val met = """{"requirement": 1, "met": false}"""
        listOf("", met, "$met, $met", """$met, {"requirement": 3, "met": false}""", """$met, {"requirement": 2, "met": false}, $met""").forEach {
            malformed("요구 사항 2개마다", """{"summary": "s", "outcome": "ISSUES", "findings": [$it], "issues": [{"title": "t", "body": "b", "doneWhen": ["c"]}]}""", later)
        }
        malformed("met이", """{"summary": "s", "outcome": "ISSUES", "findings": [{"requirement": 1, "met": "yes"}]}""", later)
    }

    @Test
    @DisplayName("말이 어긋나거나 정해 둔 것을 넘은 답은 받지 않는다")
    fun refusesMalformed() {
        fun withIssues(items: String): String = """{"requirements": ["요구"], "summary": "s", "outcome": "ISSUES", "issues": [$items]}"""
        val issue = """{"title": "t", "body": "b", "doneWhen": ["c"]}"""
        malformed("outcome이 ISSUES, DONE, QUESTION", issues("s").replace("ISSUES", "MAYBE"), first)
        malformed("summary에 글이 없습니다", issues(" "), first)
        malformed("모두 채웠다고 했는데", done("src/Login.kt").replace("DONE", "ISSUES").replaceFirst("{", """{"issues": [$issue], """), later)
        malformed("DONE인데 issues", done("src/Login.kt").replaceFirst("{", """{"issues": [$issue], """), later)
        malformed("DONE인데 question", done("src/Login.kt").replaceFirst("{", """{"question": {}, """), later)
        malformed("issues가 배열이", """{"requirements": ["요구"], "summary": "s", "outcome": "ISSUES", "issues": "t"}""", first)
        malformed("1개부터 8개까지인데 0개", withIssues(""), first)
        malformed("1개부터 8개까지인데 9개", withIssues((1..9).joinToString { issue }), first)
        malformed("1개부터 2개까지인데 3개", withIssues((1..3).joinToString { issue }), GoalPlanTerms(emptyList(), true, issuesLeft = 2))
        malformed("너무 깁니다", withIssues("""{"title": "${"가".repeat(201)}", "body": "b", "doneWhen": ["c"]}"""), first)
        malformed("너무 깁니다", withIssues("""{"title": "t", "body": "${"가".repeat(10_001)}", "doneWhen": ["c"]}"""), first)
        listOf("", """, "doneWhen": []""", """, "doneWhen": "c"""", """, "doneWhen": [" "]""", """, "doneWhen": ["1","2","3","4","5","6"]""").forEach { malformed("doneWhen", withIssues("""{"title": "t", "body": "b"$it}"""), first) }
        malformed("한 줄이어야", withIssues("""{"title": "a\nb", "body": "b", "doneWhen": ["c"]}"""), first)
        malformed("쓸 수 없는 글자", withIssues("""{"title": "t", "body": "a\u0000b", "doneWhen": ["c"]}"""), first)
        malformed("body에 글이 없습니다", withIssues("""{"title": "t", "body": "  ", "doneWhen": ["c"]}"""), first)
        listOf("1", "2", "0", "\"1\"", "[1]", "[\"1\"]", "{}").forEach { malformed("after에는", withIssues("""{"title": "t", "body": "b", "doneWhen": ["c"], "after": $it}"""), first) }

        // 더 만들 수 있는 이슈가 없는 것은 답의 잘못이 아니다. 사람에게 물을 수 있게 읽는다.
        assertEquals(3, (read(withIssues((1..3).joinToString { issue }), GoalPlanTerms(emptyList(), true, issuesLeft = 0)) as GoalPlan.Issues).issues.size)
    }

    @Test
    @DisplayName("이어 가는 이슈는 그만둘 것만 까닭과 함께 적는다. 적지 않은 것은 이어 가므로 새 이슈가 없어도 된다. 끝났다고 하려면 모두 그만둬야 한다")
    fun readsStops() {
        fun answer(stop: String, issues: String = "", outcome: String = "ISSUES", met: Boolean = false): String =
            """{"summary": "s", "outcome": "$outcome", "findings": [{"requirement": 1, "met": $met, "evidence": ["README.md"]}, {"requirement": 2, "met": true, "evidence": ["README.md"]}], "stop": [$stop], "issues": [$issues]}"""
        fun stop(issue: Any, reason: String = "어긋난다"): String = """{"issue": $issue, "reason": "$reason"}"""
        // 3은 4와 2를 기다리고, 5는 이미 PR이 있다. 4는 방금 병합됐다.
        val carried: List<GoalIssueProgress> = listOf(progress(2, GoalIssueState.RUNNING), progress(3, GoalIssueState.TODO, after = listOf(4, 2)), progress(4, GoalIssueState.DONE), progress(5, GoalIssueState.TODO, after = listOf(4)))
        val terms = GoalPlanTerms(later.requirements, canWriteRequirements = false, issuesLeft = 20, carried = carried)

        val plan: GoalPlan.Issues = read(answer("${stop(2)}, ${stop(3, "둘을 기다린다")}"), terms) as GoalPlan.Issues
        assertEquals("[2 어긋난다, 3 둘을 기다린다] 0", "${plan.stops.map { "${it.issue} ${it.reason}" }} ${plan.issues.size}")
        assertEquals(emptyList<PlannedStop>(), read(answer(""), terms).stops)
        // 이미 끝난 것을 그만둬도 뒤의 것은 할 수 있다.
        assertEquals(listOf(4), read(answer(stop(4)), terms).stops.map { it.issue })
        malformed("그것을 기다리는 3번도", answer(stop(2)), terms)
        malformed("이어 가는 이슈의 번호가 아닙니다", answer(stop(1)), terms)
        malformed("이어 가는 이슈의 번호가 아닙니다", answer(stop(2)), later)
        malformed("두 번", answer("${stop(3)}, ${stop(3)}"), terms)
        malformed("숫자가 아닙니다", answer(stop("\"3\"")), terms)
        malformed("reason에 글이 없습니다", answer(stop(3, " ")), terms)
        malformed("1개부터 8개까지인데 0개", answer(listOf(2, 3, 4, 5).joinToString { stop(it) }), terms)

        malformed("5번이 stop에 없습니다", answer("${stop(2)}, ${stop(3)}", outcome = "DONE", met = true), terms)
        assertTrue(read(answer(listOf(2, 3, 5).joinToString { stop(it) }, outcome = "DONE", met = true), terms) is GoalPlan.Done)
    }

    @Test
    @DisplayName("agent가 본 지시 가운데 아직 반영하지 않은 것이 있으면 요구 사항을 꼭 다시 적게 한다")
    fun requiresRewritingAfterInstruction() {
        fun terms(createdAt: Long, seenBy: Int?): GoalPlanTerms = GoalPlanTerms.of(
            goal(listOf("요구")), emptyList(), listOf(progress(1, GoalIssueState.RUNNING, round = 1), progress(2, GoalIssueState.RUNNING, round = 2)), emptyList(),
            listOf(GoalInstruction(GoalId("gol_1"), 1, "바꾼다", "octocat", Instant.ofEpochSecond(createdAt), seenBy)), startedAt = Instant.ofEpochSecond(40),
        )
        assertEquals(listOf("true true", "false false", "false false"), listOf(terms(40, null), terms(41, null), terms(40, 1)).map { "${it.canWriteRequirements} ${it.mustWriteRequirements}" })
        assertEquals(listOf(1), terms(40, null).carried.map { it.issue.number })
        val kept = """{"summary": "s", "outcome": "ISSUES", "findings": [{"requirement": 1, "met": false}], "issues": []}"""
        malformed("requirements를 모두 다시", kept, terms(40, null))
        assertEquals(listOf("바뀐 것"), read(kept.replaceFirst("{", """{"requirements": ["바뀐 것"], """), terms(40, null)).requirements)
    }

    private fun progress(number: Int, state: GoalIssueState, after: List<Int> = emptyList(), round: Int = 1) = GoalIssueProgress(
        GoalIssue("gis_$number", GoalId("gol_1"), number, round, "이슈 $number", "본문", after, IssuePublication.NONE, null, 0, GoalIssueStatus.OPEN, null, Instant.EPOCH), task = null, pullRequest = null, state, reason = null,
    )

    @Test
    @DisplayName("사람에게 물을 것과 선택지를 읽는다")
    fun readsQuestion() {
        fun question(options: String = "\"a\", \"b\"", recommended: String = "2", text: String = "무엇으로 할까?"): String =
            """{"requirements": ["요구"], "summary": "s", "outcome": "QUESTION", "question": {"text": "$text", "options": [$options], "recommended": $recommended, "reason": "낫다"}}"""
        val asked: Question = (read(question(), first) as GoalPlan.Ask).question
        assertEquals("무엇으로 할까? [a, b] 2 낫다", with(asked) { "$text $options $recommended $reason" })

        listOf("\"a\"", "\"a\", \"a\"", (1..5).joinToString { "\"$it\"" }).forEach { malformed("options에는", question(options = it), first) }
        listOf("0", "3", "\"1\"", "null").forEach { malformed("recommended", question(recommended = it), first) }
        malformed("text에 글이 없습니다", question(text = ""), first)
        malformed("question이 없습니다", """{"requirements": ["요구"], "summary": "s", "outcome": "QUESTION"}""", first)
    }

    @Test
    @DisplayName("마지막으로 나눈 뒤에 와서 agent가 볼 수 있던 답이 있을 때만 요구 사항을 다시 적게 한다")
    fun allowsRewritingAfterAnswer() {
        fun canWrite(vararg answeredAt: Long?): Boolean {
            val rounds: List<GoalRound> = listOf(round(1, createdAt = 10, GoalOutcome.QUESTION), round(2, createdAt = 30, outcome = null))
            val answers: List<GoalAnswer> = answeredAt.map { GoalAnswer("q", it?.let { "a" }, isOpen = it == null, answeredAt = it?.let(Instant::ofEpochSecond)) }
            return GoalPlanTerms.of(goal(listOf("요구")), rounds, emptyList(), answers, startedAt = Instant.ofEpochSecond(40)).canWriteRequirements
        }
        assertEquals(listOf(false, false, true, false, true), listOf(canWrite(), canWrite(5), canWrite(20), canWrite(50), canWrite(5, 35, null)))
        assertTrue(GoalPlanTerms.of(goal(emptyList()), emptyList(), emptyList(), emptyList(), Instant.EPOCH).canWriteRequirements)
    }

    private fun goal(requirements: List<String>) = Goal(
        GoalId("gol_1"), ProjectId("prj_1"), "지시", "main", GoalStatus.ACTIVE, 2, GoalLimits(5, 20, BigDecimal(30)), requirements, IssuePublication.NONE, null, UserId("usr_1"), Instant.EPOCH, Instant.EPOCH, null,
    )

    private fun round(number: Int, createdAt: Long, outcome: GoalOutcome?) =
        GoalRound(GoalId("gol_1"), number, TaskId("tsk_$number"), outcome, null, emptyList(), null, Instant.ofEpochSecond(createdAt), null, null)

    private fun issues(summary: String): String = """{"requirements": ["요구"], "summary": "$summary", "outcome": "ISSUES", "issues": [{"title": "t", "body": "b", "doneWhen": ["c"]}]}"""

    private fun done(evidence: String): String =
        """{"summary": "s", "outcome": "DONE", "findings": [{"requirement": 1, "met": true, "evidence": ["$evidence"]}, {"requirement": 2, "met": true, "evidence": ["README.md"]}]}"""

    private fun read(response: String?, terms: GoalPlanTerms): GoalPlan = reader.read(response, terms, RepositorySnapshot(RepositoryRef("octo/sample"), FakeRepositorySnapshots.COMMIT))

    private fun malformed(reason: String, response: String?, terms: GoalPlanTerms) {
        val e: MalformedGoalPlanException = assertThrows(MalformedGoalPlanException::class.java) { read(response, terms) }
        assertTrue(reason in e.reason, "$reason: ${e.reason}")
    }
}
