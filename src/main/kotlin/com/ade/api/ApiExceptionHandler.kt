package com.ade.api

import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssuesUnreadableException
import com.ade.domain.OverlapKind
import com.ade.domain.SettingsRejectedException
import com.ade.domain.WorkOverlap
import com.ade.domain.WorkOverlapException
import java.time.Duration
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
// 응답에는 서버에 적어 둔 문구(ErrorCode, SettingsRejectedException)와, 겹치는 일의 id와 PR의 번호(WorkOverlapException)만 싣는다. 입력값, 예외 메시지, 경로는 싣지 않는다.
// ResponseEntityExceptionHandler를 상속해 Spring 내장 오류(깨진 JSON, 없는 경로 등)도 여기를 거치게 한다.
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 어떤 예외가 어떤 오류 코드인지는 ErrorCode.of에 있다. 거기에 없으면 원인을 로그에만 남긴다.
    @ExceptionHandler(Exception::class)
    fun handle(e: Exception): ResponseEntity<Any> {
        ErrorCode.of(e)?.let { errorCode ->
            return respond(errorCode, headers = headersFor(e), detail = detailOf(e) ?: errorCode.detail)
        }
        log.error("처리하지 못한 예외", e)
        return respond(ErrorCode.INTERNAL_ERROR)
    }

    // 코드의 설명만으로는 무엇을 할지 모르는 것. 입력값은 넣지 않는다.
    private fun detailOf(e: Exception): String? = when (e) {
        // 이유도 서버에 적어 둔 문구다.
        is SettingsRejectedException -> e.reason
        is WorkOverlapException -> "${ErrorCode.WORK_OVERLAP.detail} 겹치는 일: ${e.overlaps.joinToString { "${it.mark}(${labelOf(it)})" }}"
        else -> null
    }

    private fun labelOf(overlap: WorkOverlap): String = when (overlap.kind) {
        OverlapKind.TASK -> "진행 중"
        OverlapKind.PULL_REQUEST -> "PR #${overlap.pullRequestNumber} 열림"
        OverlapKind.MERGED -> "PR #${overlap.pullRequestNumber} 병합됨"
        OverlapKind.ANALYSIS -> "분석 중"
        OverlapKind.PROPOSALS -> "정하지 않은 제안"
        OverlapKind.QUESTIONS -> "답하지 않은 질문"
    }

    // GitHub가 알려 준 시간이 없으면 1분 뒤에 다시 하라고 한다.
    private fun headersFor(e: Exception): HttpHeaders {
        val wait: Duration? = when (e) {
            is GitHubUnavailableException -> e.retryAfter
            is IssuesUnreadableException -> if (e.isTemporary) e.retryAfter else return HttpHeaders.EMPTY
            else -> return HttpHeaders.EMPTY
        }
        return HttpHeaders().apply { set(HttpHeaders.RETRY_AFTER, "${(wait ?: DEFAULT_RETRY).toSeconds()}") }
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
        detail: String = errorCode.detail,
    ): ResponseEntity<Any> = ResponseEntity.status(status)
        .headers(headers)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            ProblemResponse(
                title = HttpStatus.resolve(status.value())?.reasonPhrase ?: "Error",
                status = status.value(),
                detail = detail,
                code = errorCode.code,
            ),
        )

    companion object {
        private val DEFAULT_RETRY: Duration = Duration.ofMinutes(1)
    }
}
