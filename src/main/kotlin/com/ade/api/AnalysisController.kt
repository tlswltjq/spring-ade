package com.ade.api

import com.ade.application.AcceptProposal
import com.ade.application.AnswerQuestion
import com.ade.application.CancelAnalysis
import com.ade.application.DiscardProposal
import com.ade.application.GetAnalysis
import com.ade.application.GetAnalysisSummaries
import com.ade.application.SubmitAnalysis
import com.ade.domain.AnalysisDetail
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisSubmission
import com.ade.domain.Answer
import com.ade.domain.AnswerText
import com.ade.domain.ProposalRecord
import com.ade.domain.QuestionRecord
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.net.URI
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class AnalysisController(
    private val submitAnalysis: SubmitAnalysis,
    private val getAnalysis: GetAnalysis,
    private val getAnalysisSummaries: GetAnalysisSummaries,
    private val cancelAnalysis: CancelAnalysis,
    private val acceptProposal: AcceptProposal,
    private val discardProposal: DiscardProposal,
    private val answerQuestion: AnswerQuestion,
) {
    // 분석을 접수한다. 새로 만들었으면 201, 같은 이슈의 분석이 진행 중이라 그것을 돌려주면 200이다. 그 분석의 에이전트가 다르면 409다.
    @PostMapping("/analyses")
    fun submit(@RequestBody request: AnalysisRequest, viewer: Viewer?): ResponseEntity<AnalysisResponse> {
        val repo: String = request.repo?.takeIf { TaskController.REPO.matches(it) } ?: throw InvalidAnalysisRequestException()
        val issue: Int = request.issue?.takeIf { it > 0 } ?: throw InvalidAnalysisRequestException()
        val agent: String = request.agent ?: throw InvalidAnalysisRequestException()

        val submission: AnalysisSubmission = submitAnalysis.execute(repo, issue, agent)

        val body: AnalysisResponse = AnalysisResponse.from(getAnalysis.execute(submission.analysis.id, viewer))
        if (!submission.created) return ResponseEntity.ok(body)
        return ResponseEntity.status(HttpStatus.CREATED).location(URI("/analyses/${body.id}")).body(body)
    }

    @GetMapping("/analyses/{id}")
    fun get(@PathVariable id: String, viewer: Viewer?): AnalysisResponse = AnalysisResponse.from(getAnalysis.execute(AnalysisId(id), viewer))

    // 끝난 분석을 에이전트의 버전마다 모은다. 분석의 id는 "ana_"로 시작해 이 경로와 겹치지 않는다.
    @GetMapping("/analyses/summary")
    fun getSummaries(viewer: Viewer?): List<AnalysisSummaryResponse> = getAnalysisSummaries.execute(viewer).map { AnalysisSummaryResponse.from(it) }

    // 기다리는 분석이면 바로 CANCELED가 되고 200이다. 실행 중이면 취소를 받아 두고 202다. 보낸 모델 호출의 답을 받으면 멈추고 CANCELED가 된다.
    @PostMapping("/analyses/{id}/cancel")
    fun cancel(@PathVariable id: String, viewer: Viewer?): ResponseEntity<AnalysisResponse> {
        cancelAnalysis.execute(AnalysisId(id), viewer)
        val detail: AnalysisDetail = getAnalysis.execute(AnalysisId(id), viewer)
        return ResponseEntity.status(if (detail.record.analysis.cancelRequested) HttpStatus.ACCEPTED else HttpStatus.OK).body(AnalysisResponse.from(detail))
    }

    // 질문에 답한다. 같은 답을 다시 보내면 그대로 200이고, 이미 다르게 답했으면 409다.
    @PostMapping("/analyses/{id}/questions/{number}/answer")
    fun answer(@PathVariable id: String, @PathVariable number: Int, @RequestBody request: AnswerRequest, viewer: Viewer?): AnalysisResponse {
        // 둘 다 있으면 합친 길이는 선택지를 아는 QuestionAnswerer가 본다.
        val text: String? = request.text?.let { AnswerText.clean(it) }
        if ((request.option == null && text == null) || (text != null && text.length !in 1..Answer.MAX_LENGTH)) throw InvalidAnswerException()
        answerQuestion.execute(AnalysisId(id), number, request.option, text, viewer)
        return AnalysisResponse.from(getAnalysis.execute(AnalysisId(id), viewer))
    }

    // 제안을 작업으로 맡긴다. 답은 POST /tasks와 같다. 같은 요청을 다시 보내면 200과 그 작업이고, 이미 다르게 정한 제안이면 409다.
    // 답하지 않은 질문이 있거나, 먼저 할 제안을 아직 정하지 않았어도 409다.
    @PostMapping("/analyses/{id}/proposals/{number}/accept")
    fun accept(
        @PathVariable id: String,
        @PathVariable number: Int,
        @RequestBody(required = false) request: AcceptRequest?,
        viewer: Viewer?,
    ): ResponseEntity<TaskResponse> {
        TaskController.validate(request?.scope, request?.instruction)
        return TaskController.respond(
            acceptProposal.execute(AnalysisId(id), number, request?.scope, request?.instruction, request?.agent, request?.after?.let { TaskController.readPriors(it) ?: throw InvalidTaskRequestException() }, viewer),
        )
    }

    // 맡기지 않을 제안을 버린다. 이미 버렸으면 그대로 200이고, 이미 맡겼으면 409다.
    @PostMapping("/analyses/{id}/proposals/{number}/discard")
    fun discard(@PathVariable id: String, @PathVariable number: Int, viewer: Viewer?): AnalysisResponse {
        discardProposal.execute(AnalysisId(id), number, viewer)
        return AnalysisResponse.from(getAnalysis.execute(AnalysisId(id), viewer))
    }
}

class AnalysisRequest(
    val repo: String?,
    val issue: Int?,
    // 실행기가 SPRING_AI인 에이전트의 이름.
    val agent: String?,
)

// 적어도 하나는 적는다.
class AnswerRequest(
    // 고른 선택지의 번호. 1부터 센다.
    val option: Int?,
    // option이 있으면 고른 것에 덧붙인 조건이고, 없으면 선택지에 없는 답이다.
    val text: String?,
)

// 적지 않은 scope와 instruction은 제안의 것을 그대로 쓴다.
class AcceptRequest(
    val scope: String?,
    val instruction: String?,
    // 작업을 맡을 에이전트의 이름. 없으면 기본 에이전트다.
    val agent: String?,
    // 제안의 순서 대신 기다릴 작업의 id. 하나면 글로, 여럿이면 배열로 적는다. 앞의 제안을 다른 작업으로 다시 맡겼을 때 적는다.
    @param:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
    val after: List<String?>?,
)

// 아직 정해지지 않은 값은 null이다.
class AnalysisResponse(
    val id: String,
    val repo: String,
    val issue: Int,
    val agent: String,
    val status: String,
    // 취소를 받아 멈추는 중이다.
    val cancelRequested: Boolean,
    // 기다리는 분석이 지금 실행될 수 없는 이유. 차례만 기다리거나 기다리는 분석이 아니면 null이다.
    val waiting: WaitResponse?,
    // 이슈를 어떻게 이해했고 왜 이렇게 나눴는지. 바꿀 것이 없다고 보았으면 proposals가 비어 있고 여기에 이유가 있다.
    val summary: String?,
    // 제안을 맡기기 전에 사람이 정할 것.
    val questions: List<QuestionResponse>,
    val proposals: List<ProposalResponse>,
    val failureReason: String?,
    // 읽은 commit.
    val commit: String?,
    val agentVersion: Int?,
    val model: String?,
    val resource: String?,
    // 앞의 에이전트 대신 이어 맡았으면 그 이유.
    val resourceReason: String?,
    val modelCalls: Int?,
    val toolCalls: Int?,
    val usage: UsageResponse?,
    // 자원의 예산에서 뺀 금액. 쓴 양을 모르면 예약한 금액이다.
    val chargedUsd: BigDecimal?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
) {
    companion object {
        fun from(detail: AnalysisDetail): AnalysisResponse = with(detail) {
            AnalysisResponse(
                id = record.analysis.id.value,
                repo = record.analysis.repo,
                issue = record.analysis.issueNumber,
                agent = record.analysis.agentName,
                status = record.analysis.status.name,
                cancelRequested = record.analysis.cancelRequested,
                waiting = wait?.let { WaitResponse.from(it) },
                summary = record.summary,
                questions = record.questions.map { QuestionResponse.from(it) },
                proposals = record.proposals.map { ProposalResponse.from(it) },
                failureReason = record.failureReason,
                commit = record.commit,
                agentVersion = record.agentVersion,
                model = record.model,
                resource = record.resourceName,
                resourceReason = record.resourceReason,
                modelCalls = record.modelCalls,
                toolCalls = record.toolCalls,
                usage = record.usage?.let { usage -> UsageResponse(usage.complete, usage.models.map { ModelUsageResponse.from(it) }) },
                chargedUsd = record.chargedUsd,
                createdAt = record.analysis.createdAt,
                startedAt = record.startedAt,
                finishedAt = record.finishedAt,
            )
        }
    }
}

class QuestionResponse(
    val number: Int,
    val question: String,
    val options: List<String>,
    // 추천하는 선택지의 번호. 1부터 센다.
    val recommended: Int,
    val reason: String,
    // 아직 답하지 않았으면 null이다. 선택지에 덧붙인 조건은 다음 줄에 "덧붙인 말: "로 시작한다.
    val answer: String?,
    val answeredAt: Instant?,
) {
    companion object {
        fun from(record: QuestionRecord) = with(record.question) {
            QuestionResponse(record.number, text, options, recommended, reason, record.answer?.text, record.answer?.answeredAt)
        }
    }
}

class ProposalResponse(
    val number: Int,
    // 이슈 전체를 작업 하나로 맡기자는 것이면 null이다.
    val scope: String?,
    val instruction: String,
    val reason: String,
    val evidenceFiles: List<String>,
    // 이 작업보다 먼저 병합되어야 하는 제안의 번호. 없으면 null이다.
    val after: Int?,
    // ACCEPTED(그대로 맡겼다), EDITED(고쳐서 맡겼다), DISCARDED(버렸다). 아직 정하지 않았으면 null이다.
    val decision: String?,
    // 맡겨서 만들어진 작업.
    val taskId: String?,
    val decidedAt: Instant?,
) {
    companion object {
        fun from(record: ProposalRecord) = with(record.proposal) {
            ProposalResponse(record.number, scope, instruction, reason, evidenceFiles, after, record.decision?.type?.name, record.decision?.taskId?.value, record.decision?.decidedAt)
        }
    }
}

// 요청 본문의 값이 올바르지 않다.
class InvalidAnalysisRequestException : RuntimeException()

// 답이 비었거나 너무 길다.
class InvalidAnswerException : RuntimeException()
