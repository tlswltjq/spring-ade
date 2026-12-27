package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.domain.LoginExpiredException
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatusCode
import org.springframework.ui.Model
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

// 화면에서 난 오류를 화면으로 보여 준다. API의 오류는 ApiExceptionHandler가 맡는다. 여기처럼 고정 문구만 보여 주고 원인은 로그에 남긴다.
@ControllerAdvice(basePackageClasses = [PageExceptionHandler::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class PageExceptionHandler {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 주소의 값이 올바르지 않다. 예: 없는 stage, 깨진 percent-encoding(%zz).
    @ExceptionHandler(MethodArgumentTypeMismatchException::class, InvalidParameterException::class)
    fun badAddress(e: Exception, response: HttpServletResponse, model: Model): String = show(ErrorCode.REQUEST_REJECTED, response, model)

    // 이유를 읽는 것보다 다시 로그인하는 것이 먼저다.
    @ExceptionHandler(LoginExpiredException::class)
    fun loginAgain(): String = "redirect:/login?error=${ErrorCode.LOGIN_REQUIRED.code}"

    @ExceptionHandler(Exception::class)
    fun handle(e: Exception, response: HttpServletResponse, model: Model): String {
        ErrorCode.of(e)?.let { return show(it, response, model) }
        // Spring이 상태 코드를 정해 둔 오류다. 예: 지원하지 않는 메서드, 빠진 값.
        if (e is ErrorResponse && e.statusCode.is4xxClientError) return show(ErrorCode.REQUEST_REJECTED, response, model, e.statusCode)
        log.error("화면을 그리다가 처리하지 못한 예외", e)
        return show(ErrorCode.INTERNAL_ERROR, response, model)
    }

    private fun show(errorCode: ErrorCode, response: HttpServletResponse, model: Model, status: HttpStatusCode = errorCode.status): String {
        response.status = status.value()
        // DB가 멈췄으면 메뉴가 프로젝트를 읽느라 한 번 더 오래 기다린다.
        if (status.is5xxServerError) LayoutInfo.skipProjects()
        model.addAttribute("detail", errorCode.detail)
        model.addAttribute("code", errorCode.code)
        return "ui/error"
    }
}
