package com.ade.api.ui

import com.ade.api.ViewerSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

// 모든 화면의 위에 보여 줄 것. templates/ui/layout.html이 읽는다. 로그인은 ade.mode=app에만 있다.
@Component
class LayoutInfo(
    private val viewerSource: ObjectProvider<ViewerSource>,
) {
    val hasLogin: Boolean get() = viewerSource.ifAvailable != null

    val home: String get() = if (hasLogin) "/ui/projects" else "/ui/tasks"

    // 로그인한 사람의 GitHub 이름. 로그인이 없는 서버거나 아직 로그인하지 않았으면 null이다.
    val login: String?
        get() {
            val request: ServletRequestAttributes = RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes ?: return null
            return viewerSource.ifAvailable?.findViewer(request.request)?.login
        }

    // 로그인하기 전에는 갈 수 있는 화면이 없다.
    val showsMenu: Boolean get() = !hasLogin || login != null
}
