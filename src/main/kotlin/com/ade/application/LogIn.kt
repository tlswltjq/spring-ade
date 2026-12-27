package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubUser
import com.ade.domain.GitHubUsers
import com.ade.domain.LoginRefusedException
import com.ade.domain.Operator
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import com.ade.domain.ViewerRegistrar
import org.springframework.stereotype.Service

// 기능: GitHub에 로그인한 사람을 확인해 들인다. 운영자가 아니면 LoginRefusedException이고 아무것도 저장하지 않는다.
@Service
@ConditionalOnAppMode
class LogIn(
    private val gitHubUsers: GitHubUsers,
    private val operator: Operator,
    private val viewerRegistrar: ViewerRegistrar,
) {
    fun execute(token: UserToken): Viewer {
        val user: GitHubUser = gitHubUsers.findOwner(token)
        if (user.id != operator.gitHubUserId) throw LoginRefusedException()
        return viewerRegistrar.register(user)
    }
}
