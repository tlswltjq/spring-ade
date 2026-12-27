package com.ade.api

import com.ade.domain.LoginExpiredException
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

// 요청을 보낸 사람을 session에서 찾는다. ade.mode=app일 때만 bean이 있다.
interface ViewerSource {
    // 로그인하지 않았으면 null이다.
    fun findViewer(request: HttpServletRequest): Viewer?

    // 그 사람의 GitHub token. 기한이 지나 새로 받을 수 없으면 null이다.
    fun findToken(request: HttpServletRequest): UserToken?
}

// controller가 Viewer와 UserToken을 parameter로 받게 한다. local에는 로그인이 없어 Viewer?로 받으면 null이다.
@Configuration
class CurrentViewerConfiguration(
    private val viewerSource: ObjectProvider<ViewerSource>,
) : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers += resolver(Viewer::class.java) { source, request -> source.findViewer(request) }
        resolvers += resolver(UserToken::class.java) { source, request -> source.findToken(request) }
    }

    private fun resolver(type: Class<*>, find: (ViewerSource, HttpServletRequest) -> Any?) = object : HandlerMethodArgumentResolver {
        override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == type

        override fun resolveArgument(parameter: MethodParameter, container: ModelAndViewContainer?, request: NativeWebRequest, binderFactory: WebDataBinderFactory?): Any? {
            val source: ViewerSource? = viewerSource.ifAvailable
            val found: Any? = source?.let { find(it, checkNotNull(request.getNativeRequest(HttpServletRequest::class.java))) }
            // 로그인을 쓰는 서버에서는 비워 두고 넘어가지 않는다. 비우면 모든 것을 보게 된다.
            if (found == null && (source != null || !parameter.isOptional)) throw LoginExpiredException()
            return found
        }
    }
}
