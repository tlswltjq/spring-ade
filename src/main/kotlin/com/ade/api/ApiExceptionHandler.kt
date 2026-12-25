package com.ade.api

import com.ade.domain.ActiveAnalysisExistsException
import com.ade.domain.ActiveTaskExistsException
import com.ade.domain.AgentNotFoundException
import com.ade.domain.AgentNotRegisteredException
import com.ade.domain.AgentNotSuitableException
import com.ade.domain.AgentRejectedException
import com.ade.domain.AgentRejection
import com.ade.domain.AnalysisNotCancelableException
import com.ade.domain.AnalysisNotFoundException
import com.ade.domain.AnotherTaskActiveException
import com.ade.domain.DifferentAgentException
import com.ade.domain.DifferentAnalysisAgentException
import com.ade.domain.DifferentInstructionException
import com.ade.domain.DifferentPriorTaskException
import com.ade.domain.InstructionTooLongException
import com.ade.domain.PriorProposalUndecidedException
import com.ade.domain.PriorTaskRejectedException
import com.ade.domain.ProposalAlreadyDecidedException
import com.ade.domain.ProposalNotFoundException
import com.ade.domain.QuestionAlreadyAnsweredException
import com.ade.domain.QuestionNotFoundException
import com.ade.domain.QuestionsUnansweredException
import com.ade.domain.RepositoryNotAllowedException
import com.ade.domain.TaskNotCancelableException
import com.ade.domain.TaskNotFoundException
import com.ade.domain.TaskNotRetryableException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

// 모든 오류를 같은 모양(RFC 9457 Problem Details, application/problem+json)으로 돌려준다.
// 응답에는 ErrorCode의 고정 문구만 싣는다. 입력값, 예외 메시지, 경로는 싣지 않는다.
// ResponseEntityExceptionHandler를 상속해 Spring 내장 오류(깨진 JSON, 없는 경로 등)도 여기를 거치게 한다.
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(InvalidTaskRequestException::class)
    fun invalidTaskRequest(e: InvalidTaskRequestException): ResponseEntity<Any> = respond(ErrorCode.INVALID_TASK_REQUEST)

    @ExceptionHandler(RepositoryNotAllowedException::class)
    fun repositoryNotAllowed(e: RepositoryNotAllowedException): ResponseEntity<Any> = respond(ErrorCode.REPOSITORY_NOT_ALLOWED)

    @ExceptionHandler(TaskNotFoundException::class)
    fun taskNotFound(e: TaskNotFoundException): ResponseEntity<Any> = respond(ErrorCode.TASK_NOT_FOUND)

    @ExceptionHandler(ActiveTaskExistsException::class)
    fun taskSubmitConflict(e: ActiveTaskExistsException): ResponseEntity<Any> = respond(ErrorCode.TASK_SUBMIT_CONFLICT)

    @ExceptionHandler(DifferentInstructionException::class)
    fun differentInstruction(e: DifferentInstructionException): ResponseEntity<Any> = respond(ErrorCode.DIFFERENT_INSTRUCTION)

    @ExceptionHandler(TaskNotRetryableException::class)
    fun taskNotRetryable(e: TaskNotRetryableException): ResponseEntity<Any> = respond(ErrorCode.TASK_NOT_RETRYABLE)

    @ExceptionHandler(AnotherTaskActiveException::class)
    fun anotherTaskActive(e: AnotherTaskActiveException): ResponseEntity<Any> = respond(ErrorCode.ANOTHER_TASK_ACTIVE)

    @ExceptionHandler(TaskNotCancelableException::class)
    fun taskNotCancelable(e: TaskNotCancelableException): ResponseEntity<Any> = respond(ErrorCode.TASK_NOT_CANCELABLE)

    @ExceptionHandler(InvalidAgentRequestException::class)
    fun invalidAgentRequest(e: InvalidAgentRequestException): ResponseEntity<Any> = respond(ErrorCode.INVALID_AGENT_REQUEST)

    @ExceptionHandler(AgentNotFoundException::class)
    fun agentNotFound(e: AgentNotFoundException): ResponseEntity<Any> = respond(ErrorCode.AGENT_NOT_FOUND)

    @ExceptionHandler(AgentNotRegisteredException::class)
    fun agentNotRegistered(e: AgentNotRegisteredException): ResponseEntity<Any> = respond(ErrorCode.AGENT_NOT_REGISTERED)

    @ExceptionHandler(AgentNotSuitableException::class)
    fun agentNotSuitable(e: AgentNotSuitableException): ResponseEntity<Any> = respond(ErrorCode.AGENT_NOT_SUITABLE)

    @ExceptionHandler(DifferentAgentException::class)
    fun differentAgent(e: DifferentAgentException): ResponseEntity<Any> = respond(ErrorCode.DIFFERENT_AGENT)

    @ExceptionHandler(PriorTaskRejectedException::class)
    fun priorTaskRejected(e: PriorTaskRejectedException): ResponseEntity<Any> = respond(ErrorCode.PRIOR_TASK_REJECTED)

    @ExceptionHandler(DifferentPriorTaskException::class)
    fun differentPriorTask(e: DifferentPriorTaskException): ResponseEntity<Any> = respond(ErrorCode.DIFFERENT_PRIOR_TASK)

    @ExceptionHandler(AgentRejectedException::class)
    fun agentRejected(e: AgentRejectedException): ResponseEntity<Any> = respond(
        when (e.rejection) {
            AgentRejection.RESOURCE_NOT_REGISTERED -> ErrorCode.RESOURCE_NOT_REGISTERED
            AgentRejection.RESOURCE_NOT_SUPPORTED -> ErrorCode.RESOURCE_NOT_SUPPORTED
            AgentRejection.RESOURCE_BUDGET_TOO_SMALL -> ErrorCode.RESOURCE_BUDGET_TOO_SMALL
            AgentRejection.TOOL_NOT_SUPPORTED -> ErrorCode.TOOL_NOT_SUPPORTED
            AgentRejection.MODEL_PRICE_NOT_REGISTERED -> ErrorCode.MODEL_PRICE_NOT_REGISTERED
            AgentRejection.EXECUTOR_CHANGED -> ErrorCode.EXECUTOR_CHANGED
            AgentRejection.FALLBACK_NOT_SUITABLE -> ErrorCode.FALLBACK_NOT_SUITABLE
        },
    )

    @ExceptionHandler(InvalidAnalysisRequestException::class)
    fun invalidAnalysisRequest(e: InvalidAnalysisRequestException): ResponseEntity<Any> = respond(ErrorCode.INVALID_ANALYSIS_REQUEST)

    @ExceptionHandler(AnalysisNotFoundException::class)
    fun analysisNotFound(e: AnalysisNotFoundException): ResponseEntity<Any> = respond(ErrorCode.ANALYSIS_NOT_FOUND)

    @ExceptionHandler(DifferentAnalysisAgentException::class)
    fun differentAnalysisAgent(e: DifferentAnalysisAgentException): ResponseEntity<Any> = respond(ErrorCode.DIFFERENT_ANALYSIS_AGENT)

    @ExceptionHandler(ActiveAnalysisExistsException::class)
    fun analysisSubmitConflict(e: ActiveAnalysisExistsException): ResponseEntity<Any> = respond(ErrorCode.ANALYSIS_SUBMIT_CONFLICT)

    @ExceptionHandler(AnalysisNotCancelableException::class)
    fun analysisNotCancelable(e: AnalysisNotCancelableException): ResponseEntity<Any> = respond(ErrorCode.ANALYSIS_NOT_CANCELABLE)

    @ExceptionHandler(ProposalNotFoundException::class)
    fun proposalNotFound(e: ProposalNotFoundException): ResponseEntity<Any> = respond(ErrorCode.PROPOSAL_NOT_FOUND)

    @ExceptionHandler(ProposalAlreadyDecidedException::class)
    fun proposalAlreadyDecided(e: ProposalAlreadyDecidedException): ResponseEntity<Any> = respond(ErrorCode.PROPOSAL_ALREADY_DECIDED)

    @ExceptionHandler(InvalidAnswerException::class)
    fun invalidAnswer(e: InvalidAnswerException): ResponseEntity<Any> = respond(ErrorCode.INVALID_ANSWER)

    @ExceptionHandler(QuestionNotFoundException::class)
    fun questionNotFound(e: QuestionNotFoundException): ResponseEntity<Any> = respond(ErrorCode.QUESTION_NOT_FOUND)

    @ExceptionHandler(QuestionAlreadyAnsweredException::class)
    fun questionAlreadyAnswered(e: QuestionAlreadyAnsweredException): ResponseEntity<Any> = respond(ErrorCode.QUESTION_ALREADY_ANSWERED)

    @ExceptionHandler(QuestionsUnansweredException::class)
    fun questionsUnanswered(e: QuestionsUnansweredException): ResponseEntity<Any> = respond(ErrorCode.QUESTIONS_UNANSWERED)

    @ExceptionHandler(PriorProposalUndecidedException::class)
    fun priorProposalUndecided(e: PriorProposalUndecidedException): ResponseEntity<Any> = respond(ErrorCode.PRIOR_PROPOSAL_UNDECIDED)

    @ExceptionHandler(InstructionTooLongException::class)
    fun instructionTooLong(e: InstructionTooLongException): ResponseEntity<Any> = respond(ErrorCode.INSTRUCTION_TOO_LONG)

    // 위에서 잡지 않은 모든 예외. 원인은 로그에만 남긴다.
    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<Any> {
        log.error("처리하지 못한 예외", e)
        return respond(ErrorCode.INTERNAL_ERROR)
    }

    // Spring 내장 오류는 모두 여기로 모인다. Spring이 만든 본문은 요청 값이나 파라미터 이름을 담을 수 있어 버리고,
    // 상태 코드만 살려 고정 문구로 다시 만든다.
    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        if (statusCode.is5xxServerError) {
            log.error("처리하지 못한 예외", ex)
            return respond(ErrorCode.INTERNAL_ERROR, headers = headers)
        }
        return respond(ErrorCode.REQUEST_REJECTED, statusCode, headers)
    }

    private fun respond(
        errorCode: ErrorCode,
        status: HttpStatusCode = errorCode.status,
        headers: HttpHeaders = HttpHeaders.EMPTY,
    ): ResponseEntity<Any> = ResponseEntity.status(status)
        .headers(headers)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            ProblemResponse(
                title = HttpStatus.resolve(status.value())?.reasonPhrase ?: "Error",
                status = status.value(),
                detail = errorCode.detail,
                code = errorCode.code,
            ),
        )
}
