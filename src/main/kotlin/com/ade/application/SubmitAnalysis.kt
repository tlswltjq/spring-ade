package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.AnalysisSubmission
import com.ade.domain.AnalysisSubmitter
import com.ade.domain.ProjectCatalog
import com.ade.domain.RepositoryRef
import com.ade.domain.TargetRepository
import org.springframework.stereotype.Service

// 기능: 분석 접수. ade.mode=app에서는 SubmitTask와 같이 언제나 거절한다. 저장소와 이슈 번호, 맡을 에이전트를 받아 queue에 넣는다.
@Service
class SubmitAnalysis(
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val analysisSubmitter: AnalysisSubmitter,
) {
    fun execute(repo: String, issueNumber: Int, agent: String): AnalysisSubmission {
        val repository: TargetRepository = projectCatalog.getReady(RepositoryRef(repo))
        return analysisSubmitter.submit(repository, issueNumber, agentReader.readForAnalysis(agent).profile.name)
    }
}
