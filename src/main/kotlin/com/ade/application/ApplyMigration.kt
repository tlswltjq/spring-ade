package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.MigrationMapping
import com.ade.domain.MigrationResult
import com.ade.domain.RecordMigrator
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 설정 파일로 쓰던 때의 기록을 사람이 적은 연결대로 프로젝트로 옮긴다. 여러 번 해도 결과가 같다.
@Service
@ConditionalOnAppMode
class ApplyMigration(
    private val recordMigrator: RecordMigrator,
) {
    fun execute(viewer: Viewer, mappings: List<MigrationMapping>): List<MigrationResult> = recordMigrator.apply(viewer, mappings)
}
