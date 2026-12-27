package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.ProjectCatalog
import com.ade.domain.RepositoryRef
import com.ade.domain.Submission
import com.ade.domain.TargetRepository
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import org.springframework.stereotype.Service

// 기능: 작업 접수. ade.mode=app에서는 이름만으로 맡길 수 없어 언제나 거절한다(DatabaseProjectCatalog). 저장소와 이슈 번호, 범위, 지시, 맡을 에이전트, 먼저 끝나야 할 작업을 받아 작업을 queue에 넣는다.
@Service
class SubmitTask(
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
) {
    fun execute(repo: String, issueNumber: Int, scope: String?, instruction: String?, agent: String?, after: TaskId?): Submission {
        val repository: TargetRepository = projectCatalog.getReady(RepositoryRef(repo))
        return taskSubmitter.submit(TaskOrder(repository, issueNumber, scope, instruction, agentReader.resolveName(repository, agent), after))
    }
}
