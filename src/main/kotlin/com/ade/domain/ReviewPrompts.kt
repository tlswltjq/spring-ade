package com.ade.domain

// 작은 PR은 prompt 하나로 끝낸다. 큰 PR은 parts를 먼저 읽고 prompt로 종합한다.
class ReviewPrompts(val prompt: String, val parts: List<String> = emptyList())

internal fun reviewGroups(files: List<ChangedFile>): List<List<ChangedFile>> {
    if (files.sumOf { it.patch.orEmpty().length.toLong() } <= AutoMergeRules.MAX_PATCH_LENGTH) return listOf(files)
    // 구현과 테스트가 같은 이름을 쓰면 가급적 함께 검토합니다.
    val ordered = files.sortedBy { it.path.substringAfterLast('/').substringBeforeLast('.').removeSuffix("Test").removeSuffix("Spec") }
    val groups = mutableListOf<List<ChangedFile>>()
    var group = mutableListOf<ChangedFile>()
    var length = 0
    for (file in ordered) {
        val size = file.patch.orEmpty().length
        if (length + size > AutoMergeRules.MAX_PATCH_LENGTH) {
            groups.add(group)
            group = mutableListOf()
            length = 0
        }
        group.add(file)
        length += size
    }
    groups.add(group)
    return groups
}
