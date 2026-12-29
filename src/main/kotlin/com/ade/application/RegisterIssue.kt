package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.FiledIssue
import com.ade.domain.IssueFiler
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectWorkSubmitter
import com.ade.domain.SubmissionKey
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 사람이 화면에서 적은 제목과 내용을 GitHub 이슈로 등록한다. 같은 key로 다시 요청하면 앞의 것을 돌려준다.
// 바로 한 번 해 보고, GitHub에 닿지 않으면 PENDING으로 돌려준다. 그 뒤는 서버가 이어서 한다(FileIssues). GitHub를 부르므로 트랜잭션을 열지 않는다.
@Service
@ConditionalOnAppMode
class RegisterIssue(
    private val projectAccess: ProjectAccess,
    private val projectWorkSubmitter: ProjectWorkSubmitter,
    private val issueFiler: IssueFiler,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, key: SubmissionKey, title: String, body: String): FiledIssue =
        issueFiler.file(projectWorkSubmitter.submitIssue(viewer, projectAccess.get(viewer, projectId), key, title, body).issue)
}
