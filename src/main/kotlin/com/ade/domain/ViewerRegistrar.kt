package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ViewerRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 로그인한 사람을 적는다. 처음이면 그 사람의 workspace도 만든다. 같은 사람인지는 이름이 아니라 GitHub의 숫자 id로 본다.
@Component
@ConditionalOnAppMode
class ViewerRegistrar(
    private val viewerRepository: ViewerRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    fun register(user: GitHubUser): Viewer = checkNotNull(
        transactionTemplate.execute {
            val now: Instant = Instant.now(clock)
            // 여기서 그 사람의 행이 잠긴다. 처음 로그인을 두 번 함께 해도 workspace는 하나다.
            viewerRepository.saveUser(UserId(newId("usr_")), user, now)
            viewerRepository.find(user.id) ?: run {
                viewerRepository.appendWorkspace(WorkspaceId(newId("wsp_")), user, now)
                viewerRepository.find(user.id)
            }
        },
    )

    private fun newId(prefix: String): String = prefix + UUID.randomUUID().toString().replace("-", "")
}
