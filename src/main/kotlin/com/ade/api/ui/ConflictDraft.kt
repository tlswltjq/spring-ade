package com.ade.api.ui

import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedText
import com.ade.domain.ConflictKind
import com.ade.domain.ConflictSide
import com.ade.domain.ConflictedFile
import com.ade.domain.fenced

// ADE에 충돌을 풀어 달라고 PR에 쓸 댓글의 초안. 사람이 고쳐서 쓴다. 양쪽에만 있는 글을 옮겨 적어 무엇을 지킬지 보이게 한다.
object ConflictDraft {
    private const val MAX_FILES = 5
    private const val MAX_REGIONS = 3
    private const val MAX_LINES = 10

    // 견준 것이 없으면 무엇을 지킬지 모르는 채로 쓴다.
    fun of(changes: ComparedChanges?, base: String): String {
        val files: List<ConflictedFile> = changes?.conflicts.orEmpty()
        val others: List<String> = changes?.others.orEmpty().map { it.path }
        return listOfNotNull(
            "/ade 기준 브랜치(`$base`)와의 충돌을 풀어 줘. 양쪽의 내용을 함께 남겨 줘.",
            files.take(MAX_FILES).joinToString("\n\n") { partOf(it, base) }.ifEmpty { null },
            (files.size - MAX_FILES + (changes?.omittedConflicts ?: 0)).takeIf { it > 0 }?.let { "그 밖에 충돌한 파일 ${it}개도 같은 방법으로 풀어 줘." },
            others.ifEmpty { null }?.let { paths -> "이 PR에만 있는 다른 파일의 변경은 그대로 둬: ${paths.take(MAX_FILES).joinToString { "`$it`" }}${if (paths.size > MAX_FILES) " 등" else ""}" },
            "함께 남길 수 없는 것이 있으면 고르지 말고 물어봐 줘.",
        ).joinToString("\n\n")
    }

    private fun partOf(file: ConflictedFile, base: String): String = "`${file.path}`: " + when {
        file.kind == ConflictKind.DELETED_IN_PULL_REQUEST -> "PR은 지웠지만 `$base`에서 ${if (file.patch == null && file.renamedBy != null) "이름을 바꿨어" else "고친 내용이 있어"}. 아직 필요한 내용이면 남겨 줘."
        file.kind == ConflictKind.DELETED_IN_BASE -> "`$base`에서 지운 파일이야. PR의 변경이 아직 필요하면 맞는 곳에 옮겨 줘."
        file.hidden != null -> "양쪽의 변경을 확인하고 합쳐 줘."
        file.contained -> "PR의 변경은 `$base`에 이미 있어. `$base`의 내용을 그대로 둬."
        else -> file.regions.take(MAX_REGIONS).flatMap { listOfNotNull(quote("`$base`에 있는 이 글은 지우지 마.", it.base), quote("PR의 이 글도 남겨 줘.", it.head)) }
            .ifEmpty { listOf("양쪽의 변경을 확인하고 합쳐 줘.") }
            .plus(listOfNotNull("PR에서 `${file.previousPath}`의 이름을 바꾼 것도 남겨 줘.".takeIf { file.renamedBy == ConflictSide.PULL_REQUEST }, "PR이 바꾼 실행 권한도 남겨 줘.".takeIf { file.modeChanged })).joinToString("\n")
    }

    private fun quote(request: String, text: ComparedText): String? {
        val only: List<String> = text.lines.filter { it.only }.map { it.text }
        if (only.isEmpty()) return null
        return "$request${if (only.size > MAX_LINES) " (앞의 ${MAX_LINES}줄)" else ""}\n${fenced(only.take(MAX_LINES).joinToString("\n"))}"
    }
}
