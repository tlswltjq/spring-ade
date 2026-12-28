package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeWriter
import com.ade.domain.OutsideReview
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 밖에서 연 PR(ADE의 작업이 열지 않은 것)을 어디까지 맡을지와 최종 결정권자를 저장. 맡기로 하면 이미 열려 있는 PR도 본다.
@Service
@ConditionalOnAppMode
class ChooseOutsideReview(
    private val projectAccess: ProjectAccess,
    private val autoMergeWriter: AutoMergeWriter,
) {
    // decisionMaker가 null이면 그대로 두고, 비어 있으면 기본으로 되돌린다.
    fun execute(viewer: Viewer, projectId: ProjectId, outside: OutsideReview, decisionMaker: String? = null): AutoMergePolicy =
        autoMergeWriter.chooseOutside(viewer, projectAccess.get(viewer, projectId), outside, decisionMaker)
}
