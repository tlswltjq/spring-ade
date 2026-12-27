package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.domain.WorkspaceId
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpSession
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.springframework.stereotype.Component
import org.springframework.web.util.WebUtils

// GitHub App을 설치하러 갔다가 돌아온 것이 이 session에서 시작한 것인지 보는 일회용 값(state). 마지막에 시작한 것 하나만 둔다.
@Component
@ConditionalOnAppMode
class InstallationStates {
    fun issue(request: HttpServletRequest, workspaceId: WorkspaceId): String {
        val value: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(BYTES).also { RANDOM.nextBytes(it) })
        request.session.setAttribute(ATTRIBUTE, Issued(value, workspaceId))
        return value
    }

    // 맞으면 true이고 다시 쓰지 못한다. 틀린 값으로는 지우지 않는다. 다른 사이트가 틀린 값으로 열게 해서 하던 설치를 망칠 수 없다.
    fun consume(request: HttpServletRequest, workspaceId: WorkspaceId, state: String?): Boolean {
        val session: HttpSession = request.getSession(false) ?: return false
        synchronized(WebUtils.getSessionMutex(session)) {
            val issued: Issued = session.getAttribute(ATTRIBUTE) as? Issued ?: return false
            val same: Boolean = state != null && MessageDigest.isEqual(state.toByteArray(), issued.value.toByteArray())
            if (!same || issued.workspaceId != workspaceId) return false
            session.removeAttribute(ATTRIBUTE)
            return true
        }
    }

    private class Issued(val value: String, val workspaceId: WorkspaceId)

    companion object {
        private const val ATTRIBUTE = "ade.installationState"
        private const val BYTES = 32
        private val RANDOM = SecureRandom()
    }
}
