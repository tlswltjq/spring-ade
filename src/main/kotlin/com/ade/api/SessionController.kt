package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.domain.Viewer
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

// 화면의 form이 아니라 JSON으로 부르는 쪽이 지금의 로그인과, 바꾸는 요청에 넣을 CSRF header를 읽는다.
@RestController
@ConditionalOnAppMode
class SessionController {
    @GetMapping("/api/v1/session")
    fun get(viewer: Viewer, csrfToken: CsrfToken) = SessionResponse(viewer.login, CsrfResponse(csrfToken.headerName, csrfToken.token))
}

class SessionResponse(val login: String, val csrf: CsrfResponse)

class CsrfResponse(val headerName: String, val token: String)
