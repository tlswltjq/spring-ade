package com.ade.api.ui

import com.ade.api.ErrorCode
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

// 화면에서 난 오류를 화면으로 보여 준다. API의 오류는 ApiExceptionHandler가 맡는다. 여기처럼 고정 문구만 보여 주고 원인은 로그에 남긴다.
@ControllerAdvice(basePackageClasses = [PageExceptionHandler::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class PageExceptionHandler {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 주소의 값이 올바르지 않다. 예: 없는 stage.
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun badAddress(e: MethodArgumentTypeMismatchException, response: HttpServletResponse, model: Model): String = show(ErrorCode.REQUEST_REJECTED, response, model)

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception, response: HttpServletResponse, model: Model): String {
        log.error("화면을 그리다가 처리하지 못한 예외", e)
        return show(ErrorCode.INTERNAL_ERROR, response, model)
    }

    private fun show(errorCode: ErrorCode, response: HttpServletResponse, model: Model): String {
        response.status = errorCode.status.value()
        model.addAttribute("detail", errorCode.detail)
        model.addAttribute("code", errorCode.code)
        return "ui/error"
    }
}
