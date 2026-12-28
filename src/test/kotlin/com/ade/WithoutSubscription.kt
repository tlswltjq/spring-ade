package com.ade

import com.ade.domain.AgentResource
import com.ade.domain.AgentResources
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.springframework.test.context.junit.jupiter.SpringExtension

// 구독(claude-main)을 등록하지 않은 서버에서 테스트한다. Claude Code도 anthropic-key를 쓴다. 동시에 5개, 예산은 100달러다(test의 application.yml).
class WithoutSubscription : BeforeEachCallback, AfterEachCallback {
    private var before: List<AgentResource> = emptyList()

    override fun beforeEach(context: ExtensionContext) {
        before = find(context).remove("claude-main")
    }

    override fun afterEach(context: ExtensionContext) = find(context).set(before)

    private fun find(context: ExtensionContext): AgentResources = SpringExtension.getApplicationContext(context).getBean(AgentResources::class.java)
}
