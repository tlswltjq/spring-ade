package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.MigrationMapping
import com.ade.domain.MigrationPreview
import com.ade.domain.RecordMigrator
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 설정 파일로 쓰던 때의 기록을 프로젝트로 옮기면 어떻게 되는지 미리 보기. 아무것도 바꾸지 않는다.
@Service
@ConditionalOnAppMode
class PreviewMigration(
    private val recordMigrator: RecordMigrator,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, mappings: List<MigrationMapping>): MigrationPreview = recordMigrator.preview(viewer, mappings)
}
