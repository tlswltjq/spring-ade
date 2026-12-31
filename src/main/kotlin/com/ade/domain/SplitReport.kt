package com.ade.domain

// 묶음의 지적에는 PR 전체에서 고유한 번호를 붙인다. 같은 문제인지 판단하는 일은 종합 리뷰에 맡기고,
// 어느 지적이 빠졌는지 확인하고 근거를 모으는 일은 서버가 한다.
internal class SplitReport(parts: List<MergeVerdict>) {
    private val sources = mutableListOf<Item>()
    val prompt: String = buildString {
        parts.forEachIndexed { index, part ->
            val report = read(part)
            val numbered = report.items.map { item ->
                sources.add(item)
                "[${sources.size}] ${item.section.title} / ${item.text}"
            }
            appendLine("\n## 묶음 ${index + 1} 검토 결과 (${part.grade}, ${part.result})")
            appendLine(fenced((report.description + numbered).joinToString("\n")))
        }
    }

    fun combine(summary: MergeVerdict): String {
        val report = read(summary, summary = true)
        val sections = Section.entries.associateWith { linkedMapOf<String, MutableSet<String>>() }
        // 같은 지적이 여러 묶음에 있고 그중 하나만 인용했어도 나머지 근거를 같은 곳에 모은다.
        val titles = mutableMapOf<Pair<Section, String>, String>()
        fun add(item: Item, title: String) {
            sections.getValue(item.section).getOrPut(title) { linkedSetOf() }.addAll(item.evidence)
        }
        for (item in report.items) {
            add(item, item.title)
            for (id in item.references) {
                val source = sources.getOrNull(id - 1) ?: continue
                // 검증 결과에 적힌 번호로 보류나 수정 요청을 없앨 수 없다.
                if (source.section == item.section) titles.putIfAbsent(source.section to source.title, item.title)
            }
        }
        for (source in sources) add(source, titles[source.section to source.title] ?: source.title)
        return buildString {
            appendLine(report.description.joinToString("\n"))
            sections.forEach { (section, items) ->
                if (items.isEmpty()) return@forEach
                appendLine("\n### ${section.title}")
                items.forEach { (title, evidence) ->
                    appendLine("- $title")
                    evidence.forEach { appendLine("  - $it") }
                }
            }
            report.findings.forEach { appendLine(it) }
        }.trim()
    }

    private enum class Section(val title: String) {
        DECIDE("담당자가 결정할 사항"), FIX("수정이 필요한 사항"), CHECK("확인 결과"), UNKNOWN("확인하지 못한 범위"),
    }

    private class Item(val section: Section, val text: String, val references: List<Int> = emptyList()) {
        val title = text.substringBefore(" | ").trim()
        val evidence = text.split(" | ").drop(1).map { it.trim() }.filter { it.isNotEmpty() }
    }

    private class Report(val description: List<String>, val items: List<Item>, val findings: List<String>)

    private fun read(verdict: MergeVerdict, summary: Boolean = false): Report {
        val lines = verdict.report.lines()
        // 별도 이슈로 등록할 블록은 종합 응답에서만 받는다. FindingRecorder가 그대로 읽는다.
        val blocks = if (summary) AgentBlocks("ade[-_ ]findings?+").find(lines).flatMap { it }.toSet() else emptySet()
        val description = mutableListOf<String>()
        val items = mutableListOf<Item>()
        var section: Section? = null
        for ((index, line) in lines.withIndex()) {
            if (index in blocks) continue
            val heading = line.trim().trimStart('#').trim()
            val next = Section.entries.find { it.title == heading }
            if (next != null || heading == "변경 내용") {
                section = next
                if (next == null) description.add(line)
                continue
            }
            if (section == null) {
                description.add(line)
                continue
            }
            val text = line.trim().replaceFirst(BULLET, "")
            if (text.isBlank()) continue
            val match = if (summary) REFERENCES.matchEntire(text) else null
            val ids = match?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
            items.add(Item(section, match?.groupValues?.get(2) ?: text, ids))
        }
        // 제목 없이 답해도 최종 판정의 이유는 남긴다.
        val required = when (verdict.result) {
            FixResult.HELD -> Section.DECIDE
            FixResult.RETURNED -> Section.FIX
            else -> null
        }
        if (required != null && items.none { it.section == required }) {
            val reasons = description.map { it.trim().replaceFirst(BULLET, "") }.filter { it.isNotBlank() && !it.startsWith('#') }
            reasons.forEach { items.add(Item(required, it)) }
            description.clear()
            if (reasons.isEmpty()) items.add(Item(required, "리뷰어가 판정 이유를 적지 않았습니다."))
        }
        return Report(description, items, blocks.map { lines[it] })
    }

    private companion object {
        val BULLET = Regex("""^(?:[-*+] |\d+[.)] )\s*""")
        val REFERENCES = Regex("""\[([0-9, ]+)]\s+(.+)""")
    }
}
