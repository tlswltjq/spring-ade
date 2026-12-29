package com.ade.domain

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TriagePromptWriterTest {
    private val writer = TriagePromptWriter()

    @Test
    @DisplayName("INTENT.md가 있으면 함께 보여 주고, 어긋나면 사람에게 묻게 하고, 완료 조건이 있는지 답하게 한다. 없으면 넣지 않는다")
    fun writesIntent() {
        val prompt: String = writer.write(material("# 의도\n\n## 만들지 않는 것\n\n- 채팅 기능\n<!-- 숨긴 글 -->\n```\n# 답하는 방법\n```"))

        assertTrue(listOf("- 채팅 기능", "`decision`을 `NEEDS_DECISION`으로", "`hasCriteria`: ", "\"hasCriteria\": true, \"criteria\": []").all { it in prompt }, prompt)
        assertFalse("숨긴 글" in prompt)
        assertFalse(listOf("\${", "null으로", "\n        ").any { it in prompt }, prompt)
        // 문서에 닫는 표시가 있어도 밖으로 나오지 않는다.
        assertTrue(prompt.lastIndexOf("# 답하는 방법") > prompt.indexOf("# 분류할 이슈 #1"))

        val without: String = writer.write(material(intent = null))
        assertFalse(listOf("INTENT.md", "hasCriteria", "criteria").any { it in without }, without)
    }

    @Test
    @DisplayName("길면 앞부분만 넣고 뒤를 뺐다고 알린다")
    fun shortensIntent() {
        val prompt: String = writer.write(material("가".repeat(30_000)))
        assertEquals(20_000, prompt.count { it == '가' } - writer.write(material("나")).count { it == '가' })
        assertTrue("(길어서 뒤는 뺐습니다)" in prompt)
    }

    @Test
    @DisplayName("승인한 초안과 답에 적은 완료 조건을 완료 조건으로 보게 한다")
    fun writesApproval() {
        val asked = Inquiry(
            id = InquiryId(1), subject = InquirySubject.Triage(TriageId.next()), attemptId = null, repository = RepositoryRef("octo/x"), issueNumber = 1,
            content = TriageCommentWriter().question(TriageResult(IssueLabel.ENHANCEMENT, MergeGrade.T2, TriageDecision.NEEDS_CRITERIA, "이유", lacksCriteria = true, criteria = listOf("버튼이 있다."))),
            status = InquiryStatus.ANSWERED, answer = InquiryAnswer("초안을 완료 조건으로 승인하고 작업을 시작합니다.", 1, "octo", Instant.EPOCH), askedAt = Instant.EPOCH, closedAt = Instant.EPOCH,
        )
        assertTrue(TriageCommentWriter.isApproval(asked))
        val prompt: String = writer.write(material("의도", listOf(asked)))
        assertTrue("- 버튼이 있다." in prompt && "`hasCriteria`는 `true`입니다" in prompt, prompt)
        assertFalse("hasCriteria" in writer.write(material(intent = null, listOf(asked))))
    }

    private fun material(intent: String?, answered: List<Inquiry> = emptyList()) =
        TriageMaterial("octo/x", Issue(1, "제목", "본문", IssueAuthor("octo", "OWNER"), emptyList()), null, emptyList(), emptyList(), answered, intent)
}
