package com.ade

import com.ade.api.ViewerSource
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Primary

// 진짜 로그인 없이 로그인한 사람을 정한다. @Import로 넣는다.
@Primary
@TestConfiguration
class TestLogin : ViewerSource {
    @Volatile
    var viewer: Viewer? = null

    @Volatile
    var token: UserToken? = UserToken("user-token")

    override fun findViewer(request: HttpServletRequest): Viewer? = viewer

    override fun findToken(request: HttpServletRequest): UserToken? = token
}
