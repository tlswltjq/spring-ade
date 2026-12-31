package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeWriter
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ReviewMode
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 PR을 어디까지 맡을지와 최종 결정권자를 저장. 이미 열려 있는 PR에도 바로 적용한다. 병합까지 맡지 않기로 하면 끝난 뒤에는 하나도 병합하지 않는다.
@Service
@ConditionalOnAppMode
class ChooseReviewMode(
    private val projectAccess: ProjectAccess,
    private val autoMergeWriter: AutoMergeWriter,
) {
    // decisionMaker가 null이면 그대로 두고, 비어 있으면 기본으로 되돌린다. 서버가 멈춘 이유를 보고 정했으면 seen은 본 화면의 version이다.
    fun execute(viewer: Viewer, projectId: ProjectId, mode: ReviewMode, decisionMaker: String? = null, seen: Int? = null): AutoMergePolicy =
        autoMergeWriter.chooseMode(viewer, projectAccess.get(viewer, projectId), mode, decisionMaker, seen)
}
