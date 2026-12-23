package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 다 쓴 작업 공간을 지운다. 지우지 못해도 작업의 결과는 바뀌지 않는다.
@Component
@ConditionalOnWorker
class WorkspaceCleaner(
    private val workspaceManager: WorkspaceManager,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun clean(task: Task) {
        try {
            workspaceManager.remove(task)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            log.warn("작업 공간을 지우지 못했다: task={}", task.id.value, e)
        }
    }
}
