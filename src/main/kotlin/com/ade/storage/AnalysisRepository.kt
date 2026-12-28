package com.ade.storage

import com.ade.domain.ActiveAnalysisExistsException
import com.ade.domain.AdeMode
import com.ade.domain.AgentAssignment
import com.ade.domain.AgentUsage
import com.ade.domain.Analysis
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisRecord
import com.ade.domain.AnalysisResult
import com.ade.domain.AnalysisStatus
import com.ade.domain.AnalysisSummary
import com.ade.domain.Answer
import com.ade.domain.AnswerStanding
import com.ade.domain.AnswerState
import com.ade.domain.ModelUsage
import com.ade.domain.Plan
import com.ade.domain.ProjectId
import com.ade.domain.Proposal
import com.ade.domain.ProposalDecision
import com.ade.domain.ProposalDecisionType
import com.ade.domain.ProposalRecord
import com.ade.domain.Question
import com.ade.domain.QuestionRecord
import com.ade.domain.RepositoryRef
import com.ade.domain.RevisionId
import com.ade.domain.TaskId
import com.ade.domain.WorkspaceId
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

// Data Access 레이어. 분석과 제안의 저장소다. table analysis와 analysis_proposal을 읽고 쓴다.
@Repository
class AnalysisRepository(
    private val jdbcClient: JdbcClient,
    private val json: JsonMapper,
    private val mode: AdeMode,
) {
    // 새 분석을 저장한다. 같은 이슈의 분석이 진행 중이면 ActiveAnalysisExistsException이다.
    fun append(analysis: Analysis) {
        try {
            jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at, project_id, revision_id) values (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(
                    listOf(
                        analysis.id.value, analysis.repo, analysis.issueNumber, analysis.agentName, analysis.status.name, analysis.createdAt.toDateTime(),
                        analysis.projectId?.value, analysis.revisionId?.value,
                    ),
                ).update()
        } catch (e: DuplicateKeyException) {
            throw if (e.message.orEmpty().contains("uq_analysis_active")) ActiveAnalysisExistsException() else e
        } catch (e: CannotAcquireLockException) {
            // 같은 이슈의 분석이 끝나는 순간과 겹치면 유일 제약을 확인하다가 deadlock이 날 수 있다.
            throw ActiveAnalysisExistsException()
        }
    }

    fun findActive(repository: RepositoryRef, issueNumber: Int): Analysis? =
        jdbcClient.sql("select * from analysis where repo_key = ? and issue_number = ? and active = 1").params(repository.key, issueNumber)
            .query { row, _ -> toAnalysis(row) }.optional().orElse(null)

    // 그 분석이 아직 끝나지 않았으면 부르는 쪽의 트랜잭션이 끝날 때까지 잠근다. 끝났으면 false다.
    fun lockActive(id: AnalysisId): Boolean =
        jdbcClient.sql("select id from analysis where id = ? and active = 1 for update").param(id.value).query(String::class.java).optional().isPresent

    // 그 상태인 분석. 오래된 것부터다.
    fun find(status: AnalysisStatus): List<Analysis> =
        jdbcClient.sql("select * from analysis where status = ? order by created_at, id").param(status.name).query { row, _ -> toAnalysis(row) }.list()

    // 기다리는 분석 가운데 프로젝트가 일을 맡는 것. 오래된 것부터다.
    fun findReady(): List<Analysis> = jdbcClient.sql("select a.* from analysis a where $READY order by a.created_at, a.id").param("local", mode == AdeMode.LOCAL)
        .query { row, _ -> toAnalysis(row) }.list()

    // 그 프로젝트의 실행 중인 분석.
    fun findRunning(projectId: ProjectId): List<Analysis> =
        jdbcClient.sql("select * from analysis where status = 'RUNNING' and project_id = ? order by created_at, id").param(projectId.value).query { row, _ -> toAnalysis(row) }.list()

    fun find(id: AnalysisId): Analysis? = jdbcClient.sql("select * from analysis where id = ?").param(id.value).query { row, _ -> toAnalysis(row) }.optional().orElse(null)

    // 분석과 그 질문, 제안.
    fun findRecord(id: AnalysisId): AnalysisRecord? {
        val proposals: List<ProposalRecord> = jdbcClient.sql("select * from analysis_proposal where analysis_id = ? order by proposal_number").param(id.value)
            .query { row, _ -> toProposal(row) }.list()
        val questions: List<QuestionRecord> = jdbcClient.sql("select * from analysis_question where analysis_id = ? order by question_number").param(id.value)
            .query { row, _ -> toQuestion(row) }.list()
        return jdbcClient.sql("select * from analysis where id = ?").param(id.value).query { row, _ -> toRecord(row, questions, proposals) }.optional().orElse(null)
    }

    // 새로 맡긴 것부터 한 쪽만 찾는다. undecidedOnly면 사람이 정할 것이 남은 것만이다. workspaceId가 있으면 그 작업 공간의 것만, projectId가 있으면 그 프로젝트의 것만이다.
    // 프로젝트로 거르면 index를 정해 준다. 그 index에 볼 값이 모두 있다. MySQL은 다른 index를 골라 요약까지 든 긴 행을 모두 읽거나, 모든 프로젝트의 분석을 새것부터 훑을 때가 있다.
    fun findEntries(workspaceId: WorkspaceId?, projectId: ProjectId?, undecidedOnly: Boolean, size: Int, offset: Long): List<AnalysisEntry> = jdbcClient.sql(
        """
        select a.*,
               (select count(*) from analysis_proposal p where p.analysis_id = a.id) as proposals,
               (select count(*) from analysis_proposal p where p.analysis_id = a.id and p.decision is null) as undecided,
               (select count(*) from analysis_question q where q.analysis_id = a.id and q.answer is null) as unanswered,
               ${ProjectSql.ANSWER_STATE} as answer_state
          from (select owned.id from analysis owned ${if (projectId == null) "" else "force index (ix_analysis_project)"} where ${scope("owned", workspaceId, projectId)} ${if (undecidedOnly) "and owned.id in ($UNDECIDED)" else ""}
                 order by owned.created_at desc, owned.id desc limit :size offset :offset) page
          join analysis a on a.id = page.id
         order by a.created_at desc, a.id desc
        """,
    ).param("size", size).param("offset", offset).param("workspace", workspaceId?.value).param("project", projectId?.value).query { row, _ ->
        AnalysisEntry(toAnalysis(row), row.getString("summary"), row.getString("failure_reason"), row.getInt("proposals"), row.getInt("undecided"), row.getInt("unanswered"), row.answerState())
    }.list()

    // 사람이 정할 것이 남은 분석의 수.
    fun countUndecided(workspaceId: WorkspaceId?, projectId: ProjectId?): Int = jdbcClient.sql(
        if (workspaceId == null && projectId == null) "select count(distinct analysis_id) from ($UNDECIDED) undecided"
        else "select count(*) from analysis a where a.id in ($UNDECIDED) and ${scope("a", workspaceId, projectId)}",
    ).param("workspace", workspaceId?.value).param("project", projectId?.value).query(Int::class.java).single()

    // 보여 줄 분석이 하나라도 있는지.
    fun exists(workspaceId: WorkspaceId?, projectId: ProjectId?): Boolean =
        jdbcClient.sql("select exists(select 1 from analysis a where ${scope("a", workspaceId, projectId)})")
            .param("workspace", workspaceId?.value).param("project", projectId?.value).query(Boolean::class.java).single()

    // 목록에 보일 것만 남기는 조건. 작업 공간은 ProjectSql.visible이 거르고, projectId가 있으면 parameter :project로 그 프로젝트의 것만 남긴다.
    private fun scope(alias: String, workspaceId: WorkspaceId?, projectId: ProjectId?): String =
        ProjectSql.visible(alias, workspaceId) + if (projectId == null) "" else " and $alias.project_id = :project"

    // 제안 없이 질문만 낸 분석이 지금 어떤지. 다른 분석이면 null이다. 뒤에 온 것이 여럿이면 마지막 것이다.
    fun findAnswerStanding(id: AnalysisId): AnswerStanding? = jdbcClient.sql(
        """
        select ${ProjectSql.ANSWER_STATE} as answer_state,
               (select newer.id ${ProjectSql.NEWER_ANALYSIS} order by newer.created_at desc limit 1) as newer_analysis,
               (select later.id ${ProjectSql.LATER_TASK} order by later.created_at desc limit 1) as later_task
          from analysis a where a.id = ? and a.asks_only = true
        """,
    ).param(id.value).query { row, _ ->
        AnswerStanding(checkNotNull(row.answerState()), row.getString("newer_analysis")?.let { AnalysisId(it) }, row.getString("later_task")?.let { TaskId(it) })
    }.optional().orElse(null)

    // 그 분석을 부르는 쪽의 트랜잭션이 끝날 때까지 잠근다. 없으면 false다.
    fun lock(id: AnalysisId): Boolean = jdbcClient.sql("select id from analysis where id = ? for update").param(id.value).query(String::class.java).optional().isPresent

    // 답하지 않기로 한 때를 적는다. lock으로 잠그고 기다리는 분석인지 본 뒤에 부른다.
    fun dismiss(id: AnalysisId, dismissedAt: Instant) {
        jdbcClient.sql("update analysis set dismissed_at = ? where id = ? and dismissed_at is null").params(dismissedAt.toDateTime(), id.value).update()
    }

    // 답하지 않기로 한 것을 거둔다.
    fun reopen(id: AnalysisId) {
        jdbcClient.sql("update analysis set dismissed_at = null where id = ? and dismissed_at is not null").param(id.value).update()
    }

    // 같은 이슈를 앞서 분석하며 묻고 받은 답. 제안 없이 질문만 낸 분석의 것을 마지막 limit개에서 모은다. 먼저 답한 것부터다.
    fun findEarlierAnswers(repository: RepositoryRef, issueNumber: Int, limit: Int): List<QuestionRecord> = jdbcClient.sql(
        """
        select q.*
          from (select a.id, a.created_at from analysis a
                 where a.repo_key = ? and a.issue_number = ? and a.asks_only = true and exists (select 1 from analysis_question given where given.analysis_id = a.id and given.answer is not null)
                 order by a.created_at desc, a.id desc limit ?) asked
          join analysis_question q on q.analysis_id = asked.id
         where q.answer is not null
         order by q.answered_at, asked.created_at, q.question_number
        """,
    ).params(repository.key, issueNumber, limit).query { row, _ -> toQuestion(row) }.list()

    // 그 분석이 QUEUED면 부르는 쪽의 트랜잭션이 끝날 때까지 잠근다. 아니면 false다.
    fun lockQueued(id: AnalysisId): Boolean =
        jdbcClient.sql("select id from analysis where id = ? and status = 'QUEUED' for update").param(id.value).query(String::class.java).optional().isPresent

    // QUEUED인 분석을 RUNNING으로 바꾸고, 시작할 때 정한 것을 적는다.
    fun start(id: AnalysisId, assignment: AgentAssignment, startedAt: Instant) {
        val started: Int = jdbcClient.sql(
            """
            update analysis set status = 'RUNNING', agent_version = ?, model = ?, resource_name = ?, resource_reason = ?, reserved_usd = ?, started_at = ?
             where id = ? and status = 'QUEUED'
            """,
        ).params(
            listOf(
                assignment.agent.version, assignment.agent.profile.model, assignment.reservation.resource.name, assignment.reservation.reason?.take(1000),
                assignment.reservation.usd, startedAt.toDateTime(), id.value,
            ),
        ).update()
        check(started == 1) { "기다리는 분석이 아닙니다: ${id.value}" }
    }

    // 실행할 수 없는 QUEUED인 분석을 FAILED로 끝낸다.
    fun reject(id: AnalysisId, failureReason: String, finishedAt: Instant) {
        jdbcClient.sql("update analysis set status = 'FAILED', failure_reason = ?, finished_at = ? where id = ? and status = 'QUEUED'")
            .params(failureReason.take(1000), finishedAt.toDateTime(), id.value).update()
    }

    // QUEUED인 분석을 CANCELED로 끝낸다. QUEUED가 아니면 false다.
    fun cancelQueued(id: AnalysisId, finishedAt: Instant): Boolean =
        jdbcClient.sql("update analysis set status = 'CANCELED', finished_at = ? where id = ? and status = 'QUEUED'").params(finishedAt.toDateTime(), id.value).update() == 1

    // RUNNING인 분석의 취소를 받는다. lockRunning으로 잠근 뒤에 부른다.
    fun requestCancel(id: AnalysisId) {
        jdbcClient.sql("update analysis set cancel_requested = true where id = ? and status = 'RUNNING'").param(id.value).update()
    }

    fun isCancelRequested(id: AnalysisId): Boolean =
        jdbcClient.sql("select cancel_requested from analysis where id = ?").param(id.value).query(Boolean::class.java).single()

    // 그 분석이 RUNNING이면 부르는 쪽의 트랜잭션이 끝날 때까지 잠그고, 취소를 받았는지 돌려준다. RUNNING이 아니면 null이다.
    fun lockRunning(id: AnalysisId): Boolean? =
        jdbcClient.sql("select cancel_requested from analysis where id = ? and status = 'RUNNING' for update").param(id.value).query(Boolean::class.java).optional().orElse(null)

    // RUNNING인 분석의 결과를 저장한다. lockRunning으로 잠근 뒤에 부른다.
    fun finish(id: AnalysisId, status: AnalysisStatus, result: AnalysisResult, chargedUsd: BigDecimal?, finishedAt: Instant) {
        // 분석은 모델을 하나만 쓴다.
        val usage: ModelUsage? = result.usage?.models?.singleOrNull()
        jdbcClient.sql(
            """
            update analysis set status = :status, asks_only = :asksOnly, commit_id = :commit, summary = :summary, failure_reason = :failureReason, model_calls = :modelCalls, tool_calls = :toolCalls,
                   usage_complete = :complete, input_tokens = :input, output_tokens = :output, cache_read_tokens = :cacheRead, cache_write_tokens = :cacheWrite,
                   estimated_cost_usd = :cost, charged_usd = :charged, finished_at = :finishedAt
             where id = :id and status = 'RUNNING'
            """,
        ).params(
            mapOf(
                "status" to status.name, "asksOnly" to if (status == AnalysisStatus.SUCCEEDED && result.plan?.asksOnly == true) true else null, "commit" to result.commit,
                "summary" to result.plan?.summary.takeIf { status == AnalysisStatus.SUCCEEDED },
                "failureReason" to result.failureReason?.take(1000).takeIf { status == AnalysisStatus.FAILED },
                "modelCalls" to result.modelCalls, "toolCalls" to result.toolCalls, "complete" to result.usage?.complete,
                "input" to usage?.inputTokens, "output" to usage?.outputTokens, "cacheRead" to usage?.cacheReadTokens, "cacheWrite" to usage?.cacheWriteTokens,
                "cost" to usage?.estimatedCostUsd, "charged" to chargedUsd, "finishedAt" to finishedAt.toDateTime(), "id" to id.value,
            ),
        ).update()
    }

    // 순서대로 1번부터 번호를 붙인다.
    fun appendPlan(id: AnalysisId, plan: Plan) {
        plan.questions.forEachIndexed { index, question ->
            jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, ?, ?, ?, ?, ?)")
                .params(listOf(id.value, index + 1, question.text, json.writeValueAsString(question.options), question.recommended, question.reason)).update()
        }
        plan.proposals.forEachIndexed { index, proposal ->
            jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files, after_number) values (?, ?, ?, ?, ?, ?, ?)")
                .params(listOf(id.value, index + 1, proposal.scope, proposal.instruction, proposal.reason, json.writeValueAsString(proposal.evidenceFiles), proposal.after)).update()
        }
    }

    // 질문의 답을 적는다. 이미 적었으면 바꾸지 않고 false다.
    fun answer(id: AnalysisId, number: Int, answer: Answer): Boolean =
        jdbcClient.sql("update analysis_question set answer = ?, answered_at = ? where analysis_id = ? and question_number = ? and answer is null")
            .params(answer.text, answer.answeredAt.toDateTime(), id.value, number).update() == 1

    // 어떻게 할지 아직 정하지 않은 제안이면 부르는 쪽의 트랜잭션이 끝날 때까지 잠근다. 아니면 false다.
    fun lockUndecided(id: AnalysisId, number: Int): Boolean =
        jdbcClient.sql("select decision is null from analysis_proposal where analysis_id = ? and proposal_number = ? for update")
            .params(id.value, number).query(Boolean::class.java).single()

    // 그 분석의 제안을 부르는 쪽의 트랜잭션이 끝날 때까지 모두 잠근다. 번호 순서로 잠근다.
    fun lockProposals(id: AnalysisId) {
        jdbcClient.sql("select proposal_number from analysis_proposal where analysis_id = ? order by proposal_number for update").param(id.value).query(Int::class.java).list()
    }

    // 제안을 어떻게 했는지 적는다. 이미 적었으면 바꾸지 않고 false다.
    fun decide(id: AnalysisId, number: Int, decision: ProposalDecision): Boolean =
        jdbcClient.sql("update analysis_proposal set decision = ?, task_id = ?, decided_at = ? where analysis_id = ? and proposal_number = ? and decision is null")
            .params(listOf(decision.type.name, decision.taskId?.value, decision.decidedAt.toDateTime(), id.value, number)).update() == 1

    // RUNNING인 분석을 모두 INTERRUPTED로, 취소를 받은 것은 CANCELED로 끝내고 그 수를 돌려준다. 예약한 금액을 모두 쓴 것으로 적는다.
    fun interruptRunning(failureReason: String, finishedAt: Instant): Int = jdbcClient.sql(
        """
        update analysis set status = if(cancel_requested, 'CANCELED', 'INTERRUPTED'), failure_reason = if(cancel_requested, null, ?), charged_usd = reserved_usd, finished_at = ?
         where status = 'RUNNING'
        """,
    ).params(failureReason, finishedAt.toDateTime()).update()

    // 시작한 뒤에 끝난 분석을 에이전트의 버전마다 모은다.
    fun findSummaries(workspaceId: WorkspaceId?): List<AnalysisSummary> = jdbcClient.sql(
        """
        select a.agent_name, a.agent_version, a.model,
               sum(a.status = 'SUCCEEDED') as succeeded, sum(a.status = 'FAILED') as failed,
               sum(a.status = 'INTERRUPTED') as interrupted, sum(a.status = 'CANCELED') as canceled,
               coalesce(sum(p.accepted), 0) as accepted, coalesce(sum(p.edited), 0) as edited,
               coalesce(sum(p.discarded), 0) as discarded, coalesce(sum(p.undecided), 0) as undecided,
               coalesce(sum(a.input_tokens), 0) as input_tokens, coalesce(sum(a.output_tokens), 0) as output_tokens,
               coalesce(sum(a.cache_read_tokens), 0) as cache_read_tokens, coalesce(sum(a.cache_write_tokens), 0) as cache_write_tokens,
               coalesce(sum(a.estimated_cost_usd), 0) as estimated_cost_usd,
               sum(coalesce(a.usage_complete, false) = false and a.charged_usd > 0) as unknown_usage,
               avg(if(a.usage_complete, a.estimated_cost_usd, null)) as average_cost_usd,
               avg(if(a.status = 'SUCCEEDED', timestampdiff(microsecond, a.started_at, a.finished_at), null)) as average_micros
          from analysis a
          left join (select analysis_id, sum(decision <=> 'ACCEPTED') as accepted, sum(decision <=> 'EDITED') as edited,
                            sum(decision <=> 'DISCARDED') as discarded, sum(decision is null) as undecided
                       from analysis_proposal group by analysis_id) p on p.analysis_id = a.id
         where a.started_at is not null and a.finished_at is not null and ${ProjectSql.visible("a", workspaceId)}
         group by a.agent_name, a.agent_version, a.model
         order by a.agent_name, a.agent_version desc
        """,
    ).param("workspace", workspaceId?.value).query { row, _ -> toSummary(row) }.list()

    private fun toSummary(row: ResultSet) = AnalysisSummary(
        agentName = row.getString("agent_name"),
        agentVersion = row.getInt("agent_version"),
        model = row.getString("model"),
        analyses = mapOf(
            AnalysisStatus.SUCCEEDED to row.getInt("succeeded"), AnalysisStatus.FAILED to row.getInt("failed"),
            AnalysisStatus.INTERRUPTED to row.getInt("interrupted"), AnalysisStatus.CANCELED to row.getInt("canceled"),
        ),
        decisions = mapOf(
            ProposalDecisionType.ACCEPTED to row.getInt("accepted"), ProposalDecisionType.EDITED to row.getInt("edited"),
            ProposalDecisionType.DISCARDED to row.getInt("discarded"),
        ),
        undecided = row.getInt("undecided"),
        usage = ModelUsage(
            row.getString("model"), row.getLong("input_tokens"), row.getLong("output_tokens"), row.getLong("cache_read_tokens"), row.getLong("cache_write_tokens"),
            row.getBigDecimal("estimated_cost_usd"),
        ),
        unknownUsage = row.getInt("unknown_usage"),
        averageCostUsd = row.getBigDecimal("average_cost_usd")?.setScale(6, RoundingMode.HALF_UP),
        averageDuration = row.getBigDecimal("average_micros")?.let { Duration.of(it.toLong(), ChronoUnit.MICROS) },
    )

    private fun toAnalysis(row: ResultSet) = Analysis(
        id = AnalysisId(row.getString("id")),
        repo = row.getString("repo"),
        issueNumber = row.getInt("issue_number"),
        agentName = row.getString("agent_name"),
        status = AnalysisStatus.valueOf(row.getString("status")),
        cancelRequested = row.getBoolean("cancel_requested") && row.getString("status") == AnalysisStatus.RUNNING.name,
        createdAt = checkNotNull(row.instant("created_at")),
        projectId = row.getString("project_id")?.let { ProjectId(it) },
        revisionId = row.getString("revision_id")?.let { RevisionId(it) },
    )

    private fun toRecord(row: ResultSet, questions: List<QuestionRecord>, proposals: List<ProposalRecord>): AnalysisRecord {
        val model: String? = row.getString("model")
        return AnalysisRecord(
            analysis = toAnalysis(row),
            agentVersion = row.int("agent_version"),
            model = model,
            resourceName = row.getString("resource_name"),
            resourceReason = row.getString("resource_reason"),
            startedAt = row.instant("started_at"),
            commit = row.getString("commit_id"),
            summary = row.getString("summary"),
            failureReason = row.getString("failure_reason"),
            modelCalls = row.int("model_calls"),
            toolCalls = row.int("tool_calls"),
            usage = row.getBoolean("usage_complete").takeUnless { row.wasNull() }?.let { complete ->
                // 부르기는 했지만 답을 하나도 받지 못했으면 token이 비어 있다.
                val usage: ModelUsage? = row.getLong("input_tokens").takeUnless { row.wasNull() }?.let {
                    ModelUsage(
                        checkNotNull(model), it, row.getLong("output_tokens"), row.getLong("cache_read_tokens"), row.getLong("cache_write_tokens"),
                        row.getBigDecimal("estimated_cost_usd"),
                    )
                }
                AgentUsage(listOfNotNull(usage), complete)
            },
            chargedUsd = row.getBigDecimal("charged_usd"),
            finishedAt = row.instant("finished_at"),
            questions = questions,
            proposals = proposals,
        )
    }

    private fun toQuestion(row: ResultSet) = QuestionRecord(
        number = row.getInt("question_number"),
        question = Question(row.getString("question"), strings(row.getString("options")), row.getInt("recommended"), row.getString("reason")),
        answer = row.getString("answer")?.let { Answer(it, checkNotNull(row.instant("answered_at"))) },
    )

    private fun strings(array: String): List<String> = json.readValue(array, Array<String>::class.java).toList()

    private fun toProposal(row: ResultSet) = ProposalRecord(
        number = row.getInt("proposal_number"),
        proposal = Proposal(
            scope = row.getString("scope"),
            instruction = row.getString("instruction"),
            reason = row.getString("reason"),
            evidenceFiles = strings(row.getString("evidence_files")),
            after = row.int("after_number"),
        ),
        decision = row.getString("decision")?.let {
            ProposalDecision(ProposalDecisionType.valueOf(it), row.getString("task_id")?.let(::TaskId), checkNotNull(row.instant("decided_at")))
        },
    )

    private fun ResultSet.int(column: String): Int? = getInt(column).takeUnless { wasNull() }

    companion object {
        // 기다리는 분석 가운데 꺼낼 수 있는 것. 꺼낼 때와 셀 때가 같아야 한다. 뜻과 parameter는 TaskSql의 것과 같다.
        const val READY = "a.status = 'QUEUED' and (:local or a.project_id in (${ProjectSql.READY_IDS}))"

        private const val UNDECIDED = ProjectSql.UNDECIDED
    }
}

fun ResultSet.answerState(): AnswerState? = getString("answer_state")?.let { AnswerState.valueOf(it) }
