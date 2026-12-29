package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

// 사람이 쓴 문장을 원래 뜻과 다르게 읽지 않는지 확인한다. 뜻이 분명하지 않으면 다시 물어야 한다.
// "^"는 줄바꿈이고 " / "는 다음 댓글이다. "kim:"으로 시작하면 다른 사람이 썼다. 라벨은 octo가 뗀다.
class AnswerWordingTest {
    private val askedAt: Instant = Instant.parse("2026-01-01T00:10:00Z")
    private val choosing: Inquiry = inquiry(12, listOf("모든 화면을 고칩니다.", "로그인 화면만 고칩니다.", "고치지 않습니다."))
    private val writing: Inquiry = inquiry(13, emptyList())

    // ---- 고른 번호와 반대되는 말을 조건으로 저장하는 경우

    @ParameterizedTest
    @DisplayName("1번을 고른 뒤 '번' 없이 다른 번호로 바꾸거나 다른 선택지를 말했으면 1번으로 저장하지 않는다")
    @ValueSource(strings = ["1 / 2로 할게요", "1 / 아니다, 2로 바꿀게요", "1 / 2가 낫겠네요", "1^2로 정정합니다", "1 / 두 번째로 해 주세요", "1 / 로그인 화면만 고칩니다", "1 / 잘못 골랐습니다. 로그인 화면만 고칩니다."])
    fun followsOtherOption(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("1번을 고른 뒤 1번을 물렸으면 1번으로 저장하지 않는다. 띄어쓰기를 하지 않거나 다른 말로 물려도 같다")
    @ValueSource(strings = ["1 / 1번은 안됩니다", "1 / 1번은 안돼요", "1 / 1번 하지 마", "1 / 1번은 하지 맙시다", "1 / 1번은 빼 주세요", "1 / 1번은 별로입니다", "1 / 취소합니다. 다시 생각해 보겠습니다.", "1 / 방금 쓴 답은 무시해 주세요", "1 / 아직 진행하지 마세요"])
    fun followsRetraction(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("첫 줄에 적은 번호를 다음 줄에서 반대했으면 그 번호로 저장하지 않는다")
    @ValueSource(strings = ["1번^안 됩니다. 다시 설계해 주세요", "1번^반대합니다. 이유는 성능입니다.", "1)^둘 다 별로입니다"])
    fun followsObjection(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("선택지의 목록을 옮겨 적고 2번에 표시했으면 첫 줄의 1번으로 저장하지 않는다")
    @ValueSource(strings = ["1. 모든 화면을 고칩니다. (추천)^2. 로그인 화면만 고칩니다. ← 이걸로 해 주세요", "모든 화면을 고칩니다.^로그인 화면만 고칩니다. ← 이거"])
    fun followsMarkInCopiedList(comments: String) = assertNotOption(1, comments)

    @Test
    @DisplayName("1번에 붙인 조건을, 뒤에 새로 고른 2번의 조건으로 저장하지 않는다")
    fun dropsConditionOfAbandonedOption() {
        val actual: String = read(choosing, listOf(choosing), "1^단, 결제 화면은 지웁니다 / 2번으로 하겠습니다")
        assertFalse(actual == "option 2 + 단, 결제 화면은 지웁니다", actual)
    }

    // ---- 번호가 선택지의 글과 겹치는 경우

    @ParameterizedTest
    @DisplayName("선택지의 글이 '3번', '5번'이면, '3번'이라고 쓴 것을 셋째 선택지('5번')로 저장하지 않는다")
    @ValueSource(strings = ["3번", "3번으로 해 주세요", "3번이요"])
    fun readsNumericOption(comments: String) {
        val question: Inquiry = inquiry(12, listOf("재시도하지 않습니다", "3번", "5번"))
        val actual: String = read(question, listOf(question), comments)
        assertFalse(actual.startsWith("option 3"), "선택지: ${question.content.options}, 저장된 답: $actual")
    }

    // ---- 쓴 글이 알리지 않고 빠지는 경우

    @ParameterizedTest
    @DisplayName("고른 것 말고 쓴 글을 알리지 않고 버리지 않는다")
    @CsvSource(
        delimiter = '|',
        value = [
            "1^> 이름은 그대로 두는 것도 방법입니다^^이렇게 해 주세요|이름은 그대로",
            "1^^---^_단, 로그인 화면은 건드리지 마세요_|로그인 화면은 건드리지",
            "Q12 1 / Q3 실적 화면은 빼 주세요|실적 화면은 빼",
            "Q3 실적 화면은 빼 주세요 / 1|실적 화면은 빼",
        ],
    )
    fun keepsWords(comments: String, words: String) {
        val actual: String = read(choosing, listOf(choosing), comments)
        assertTrue(words in actual || actual.startsWith("refused"), "저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("질문의 번호만 썼으면 댓글이 없는 것이 아니다. 추천을 따르지 않게 다시 묻는다")
    @ValueSource(strings = ["Q12", "Q12.", "Q12:"])
    fun readsBareLabel(comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments)
        assertFalse(actual == "none", actual)
    }

    // ---- 한 댓글에 여러 질문

    @ParameterizedTest
    @DisplayName("둘째 질문의 번호를 들여쓰거나 꾸며 적었으면, 둘째 질문의 답을 첫 질문의 답으로 저장하지 않는다")
    @ValueSource(strings = ["Q12 1^ Q13 3개로 합니다", "Q12 1^- Q13 3개로 합니다", "Q12 1^**Q13** 3개로 합니다", "Q12 1^^> **Q13. 답변이 필요합니다.**^^3개로 합니다", "Q12 1, Q13 3개로 합니다", "Q12는 1번, Q13은 3개로 합니다"])
    fun separatesDecoratedLabel(comments: String) {
        val open: List<Inquiry> = listOf(choosing, writing)
        val first: String = read(choosing, open, comments)
        assertFalse("3개로" in first && !first.startsWith("refused"), "Q12에 저장된 답: $first, Q13: ${read(writing, open, comments)}")
    }

    @ParameterizedTest
    @DisplayName("한 댓글에 답한 두 질문 가운데 하나가 먼저 끝났으면, 끝난 질문의 답을 남은 질문의 답으로 저장하지 않는다")
    @ValueSource(strings = ["Q12 1^Q13 3개로 합니다", "Q13 3개로 합니다^Q12 1", "확인했습니다.^Q12 1"])
    fun separatesClosedQuestion(comments: String) {
        val closed: Inquiry = inquiry(12, choosing.content.options, closedAt = askedAt.plusSeconds(3600))
        val actual: String = read(writing, listOf(writing), comments, former = listOf(closed))
        assertFalse("Q12 1" in actual && !actual.startsWith("refused"), "Q13에 저장된 답: $actual")
    }

    @Test
    @DisplayName("한 질문은 나중에 답하겠다고 썼으면 그 말을 답으로 저장하지 않는다")
    fun postpones() {
        val actual: String = read(writing, listOf(choosing, writing), "Q12 1^Q13은 나중에 답하겠습니다")
        assertFalse(actual.startsWith("text"), "Q13에 저장된 답: $actual")
    }

    // ---- 목표

    @ParameterizedTest
    @DisplayName("서버가 목표를 계속할지 물었을 때, 1번(계속한다)을 고른 뒤 멈추라고 했으면 계속하는 답으로 저장하지 않는다")
    @ValueSource(strings = ["1 / 멈춰 주세요. 비용이 너무 큽니다.", "1^멈춰 주세요", "1^중단", "1 / 여기서 멈춥시다", "1 / 그만하겠습니다", "더 한다 / 2로 할게요"])
    fun stopsAfterCarryOn(comments: String) {
        val actual: String = read(server, listOf(server), comments)
        assertFalse(actual.startsWith("option 1"), "저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("나누는 agent가 물었을 때, 멈추라는 말 앞뒤에 다른 말이 있어도 계속하라는 답으로 저장하지 않는다")
    @ValueSource(strings = ["중단 / 고맙습니다", "중단 / 비용이 너무 큽니다", "여기서 멈춘다. 비용이 너무 큽니다.", "1^중단", "kim:중단 / 동의합니다", "kim:중단 / lee:1"])
    fun stopsOnAgentQuestion(comments: String) {
        val answer: WrittenAnswer = answerOf(agent, listOf(agent), comments)
        assertTrue(answer is WrittenAnswer.Unusable || isStop(agent, answer), "저장된 답: ${describe(answer)}")
    }

    @Test
    @DisplayName("두 운영자가 하나는 1번, 하나는 중단이라고 썼으면 나누는 agent의 질문에서도 다시 묻는다. 멈추면 되돌릴 수 없다")
    fun asksAgainWhenOperatorsDisagree() {
        val actual: String = read(agent, listOf(agent), "kim:1 / lee:중단")
        assertTrue(actual.startsWith("refused"), "저장된 답: $actual")
    }

    // ---- 안내와 다르게 동작하는 경우

    @ParameterizedTest
    @DisplayName("조건에 횟수로 쓴 '2번'이 있으면 선택지의 번호와 구별할 수 없다. 어떻게 고쳐 쓸지 알리고 다시 묻는다")
    @ValueSource(strings = ["1^알림은 하루 2번 보냅니다", "1^로그인 시도는 3번으로 제한합니다"])
    fun readsCountInCondition(comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments)
        assertTrue("`2번` 대신 `2회`로" in actual, actual)
        assertTrue(read(choosing, listOf(choosing), comments.replace("번", "회")).startsWith("option 1"))
    }

    @Test
    @DisplayName("길이를 셀 때 고른 선택지의 글도 넣는다고 알린다")
    fun explainsLength() {
        val question: Inquiry = inquiry(12, listOf("가".repeat(300), "저것"))
        val actual: String = read(question, listOf(question), "1^" + "나".repeat(1800))
        assertTrue("고른 선택지의 글과 댓글을 모두 합해" in actual, actual)
    }

    @ParameterizedTest
    @DisplayName("질문의 댓글에 예로 든 모양(`1`)이나 자주 쓰는 모양으로 적은 번호를 목표의 질문에서 거절하지 않는다")
    @ValueSource(strings = ["`2`", "**2**", "Q15는 2번으로 해 주세요", "Q15 : 2", "2번으로 해 주세요. 감사합니다."])
    fun readsDecoratedNumber(comments: String) {
        val actual: String = read(server, listOf(server), comments)
        assertTrue(actual.startsWith("option 2"), actual)
    }

    // ---- 긴 댓글

    @Test
    @DisplayName("숫자만 5만 9천 자인 댓글도 5초 안에 읽는다")
    fun readsLongDigits() = assertFast("1\n" + "1".repeat(59_000))

    @Test
    @DisplayName("빈칸이 긴 줄이 많은 6만 자 댓글도 5초 안에 읽는다")
    fun readsLongSpaces() = assertFast("1\n" + ("1번" + " ".repeat(320) + "x\n").repeat(180))

    private fun assertFast(text: String) {
        val start: Long = System.nanoTime()
        WrittenAnswer.of(choosing, listOf(choosing), listOf(remark(0, "octo", text)), decider = "octo")
        val took: Duration = Duration.ofNanos(System.nanoTime() - start)
        assertTrue(took < Duration.ofSeconds(5), "${text.length}자를 읽는 데 ${took.toMillis()}ms")
    }

    // ---- 두 번째 재검증에서 나온 것

    @ParameterizedTest
    @DisplayName("댓글을 쓰기 전에 끝난 질문(Q11)의 번호로 적은 답을, 남은 질문(Q12)의 선택지로 저장하지 않는다")
    @ValueSource(strings = ["Q11 1^Q12 새 화면만 따로 만듭니다", "Q11 2번^Q12 새 화면만 따로 만듭니다", "Q11 1번으로 해 주세요.^Q12는 나중에 답하겠습니다", "Q11 1번으로 해 주세요", "Q11은 1번", "Q11: 2번입니다", "> **Q11. 답변이 필요합니다.**^^1^^> **Q12. 답변이 필요합니다.**^^새 화면만 따로 만듭니다"])
    fun ignoresNumberOfFormer(comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments, former = listOf(inquiry(11, listOf("이것", "저것"), closedAt = askedAt.minusSeconds(60))))
        assertFalse(actual.startsWith("option"), "Q12에 저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("1번을 고른 뒤 흔한 모양으로 2번으로 바꿨으면 1번으로 저장하지 않는다")
    @ValueSource(strings = ["1 / 2요", "1 / 2!", "1 / 2 로 할게요", "1 / (2)", "1 / 정정: 2", "1 / 1 말고 2", "1 / 2안으로 해 주세요", "1 / 2번째로 할게요", "1 / 마지막 걸로 해 주세요"])
    fun followsOtherNumber(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("1번을 고른 뒤 흔한 말로 미루거나 물렸으면 1번으로 저장하지 않는다")
    @ValueSource(strings = ["1 / 일단 보류해 주세요", "1 / 아 잠깐만요", "1 / 실수로 골랐습니다", "1 / 잘못 눌렀습니다", "1 / 이건 보류할게요", "1 / 일단 멈춰 주세요", "1 / 아직 하지 말아 주세요", "1 / 앗, 아니에요", "1 / 생각해보니 안 고치는 게 낫겠습니다", "1 / 다시 보니 안 고쳐도 되겠네요", "1 / 죄송합니다. 고치지 않는 걸로 하겠습니다", "1 / 마음이 바뀌었습니다. 안 고치는 쪽으로 해 주세요"])
    fun followsPlainRetraction(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("한 질문은 나중에 답하겠다고 썼으면 그 말을 답으로 저장하지 않는다")
    @ValueSource(strings = ["Q12 1^Q13은 확인 후 답변드리겠습니다", "Q12 1^Q13은 검토 후 답변드리겠습니다", "Q12 1^Q13은 팀과 논의 후 결정하겠습니다", "Q12 1^Q13은 고민해 보고 말씀드릴게요", "Q12 1^Q13은 다음 주에 답변드리겠습니다", "Q12 1^Q13 확인 중입니다"])
    fun postponesInPlainWords(comments: String) {
        val actual: String = read(writing, listOf(choosing, writing), comments)
        assertFalse(actual.startsWith("text"), "Q13에 저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("라벨을 뗀 사람은 쓰지 않았고 두 동료의 뜻이 다르면, 한쪽이 고른 번호로 저장하지 않는다")
    @ValueSource(strings = ["kim:1 / lee:저는 2번이 나을 것 같습니다", "kim:1 / lee:1번은 안 됩니다. 결제 화면이 깨집니다", "kim:1 / lee:반대합니다"])
    fun asksWhenColleaguesDisagree(comments: String) = assertNotOption(1, comments)

    @ParameterizedTest
    @DisplayName("선택지가 숫자라 순서인지 값인지 알 수 없는 답은 저장하지 않고 다시 묻는다")
    @ValueSource(strings = ["3", "2", "3번"])
    fun asksForNumericOption(comments: String) {
        val question: Inquiry = inquiry(12, listOf("2", "3", "5"))
        val actual: String = read(question, listOf(question), comments)
        assertTrue(actual.startsWith("refused"), "저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("이미 받은 질문의 번호로 적은 줄 때문에, 남은 두 질문의 답을 거절하거나 다른 질문의 조건으로 붙이지 않는다")
    @ValueSource(strings = ["Q11 1^Q12 2^Q13 3개로 합니다", "Q11 결제 화면은 지웁니다^Q12 2^Q13 3개로 합니다"])
    fun separatesFormerAmongSeveral(comments: String) {
        val former: List<Inquiry> = listOf(inquiry(11, listOf("이것", "저것"), closedAt = askedAt.minusSeconds(60)))
        assertEquals("option 2 / text 3개로 합니다", read(choosing, listOf(choosing, writing), comments, former) + " / " + read(writing, listOf(choosing, writing), comments, former))
    }

    @ParameterizedTest
    @DisplayName("구분선 아래에 기울임꼴로 적은 조건에 '대신'이나 'AI'가 있어도 알리지 않고 버리지 않는다")
    @ValueSource(strings = ["1^^---^_단, 결제 화면 대신 로그인 화면부터 고쳐 주세요_", "1^^---^_단, AI 추천 화면은 제외해 주세요_"])
    fun keepsItalicCondition(comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments)
        assertTrue("단," in actual || actual.startsWith("refused"), "저장된 답: $actual")
    }

    @ParameterizedTest
    @DisplayName("흔한 조건은 그대로 받는다")
    @CsvSource(
        delimiter = '|',
        value = [
            "1번으로 진행 부탁드립니다. 수고하세요!|option 1",
            "1번으로 해 주세요.^1. 결제 화면은 제외^2. 버튼 색은 그대로|option 1 + 1. 결제 화면은 제외^2. 버튼 색은 그대로",
            "1번^@kim 확인 부탁드립니다|option 1 + @kim 확인 부탁드립니다",
            "kim:1 / 2번이요|option 2",
            "Q12) 2|option 2",
            "2^^---^_이 댓글은 Claude가 작성했습니다._|option 2",
            "1^취소 버튼도 추가해 주세요|option 1 + 취소 버튼도 추가해 주세요",
            "1^안 되는 경우에는 오류를 보여 주세요|option 1 + 안 되는 경우에는 오류를 보여 주세요",
            "1^잠시 로딩 표시를 넣어 주세요|option 1 + 잠시 로딩 표시를 넣어 주세요",
            "1^버전은 2.1로 올려 주세요|option 1 + 버전은 2.1로 올려 주세요",
            "1^실수로 두 번 누르는 경우도 막아 주세요|option 1 + 실수로 두 번 누르는 경우도 막아 주세요",
            "1^잘못 입력하면 오류를 보여 주세요|option 1 + 잘못 입력하면 오류를 보여 주세요",
            "1^죄송하지만 테스트도 추가 부탁드립니다|option 1 + 죄송하지만 테스트도 추가 부탁드립니다",
            "결제 확인 후 메일로 알려 주세요|text 결제 확인 후 메일로 알려 주세요",
            "1^다만 1번에서 결제 화면은 빼 주세요|refused",
            "1^2번 조건은 빼 주세요|option 1 + 2번 조건은 빼 주세요",
            "1^1번 조건은 빼 주세요|option 1 + 1번 조건은 빼 주세요",
            "2^1번 조건은 빼 주세요|option 2 + 1번 조건은 빼 주세요",
            "1^조건 2는 빼 주세요|option 1 + 조건 2는 빼 주세요",
            "1^조건 2번은 빼 주세요|option 1 + 조건 2번은 빼 주세요",
            "1^2번 항목은 문구만 고쳐 주세요|option 1 + 2번 항목은 문구만 고쳐 주세요",
            "1^2번 조건으로 바꿔 주세요|refused",
            "1^조건 2로 해 주세요|refused",
            "1^1번 조건은 빼고 2번으로 해 주세요|refused",
        ],
    )
    fun keepsConditions(comments: String, expected: String) = assertEquals(expected, read(choosing, listOf(choosing), comments).let { if (it.startsWith("refused")) "refused" else it })

    // ---- 목표를 멈추라는 흔한 말

    @ParameterizedTest
    @DisplayName("목표를 멈추라는 흔한 말은, 서버가 물었든 나누는 agent가 물었든 계속하라는 답으로 저장하지 않는다")
    @ValueSource(
        strings = [
            "중단이요", "중단요", "중단시켜 주세요", "중단하는 게 좋겠습니다", "중단했으면 합니다", "취소하기로 했습니다", "더 하지 마세요", "더 이상 하지 마세요", "더 안 해도 됩니다", "여기까지만 할게요", "여기까지만 하고 끝내 주세요",
            "아닙니다. 여기서 끝내 주세요", "일단 멈춤", "이제 멈추겠습니다", "이 목표는 포기하겠습니다", "일단 보류해 주세요", "이제 필요 없습니다",
        ],
    )
    fun stopsInPlainWords(words: String) {
        listOf(server, agent).forEach { question ->
            listOf(words, "1 / $words", "1^$words").forEach { comments ->
                val answer: WrittenAnswer = answerOf(question, listOf(question), comments)
                assertTrue(answer is WrittenAnswer.Unusable || isStop(question, answer), "$comments, 저장된 답: ${describe(answer)}")
            }
        }
    }

    @ParameterizedTest
    @DisplayName("목표의 질문에 적은 조건에 '취소 버튼'처럼 이름으로 쓴 말이 있어도 받는다")
    @ValueSource(strings = ["1^취소 버튼은 빼 주세요", "1^결제 화면은 건드리지 마세요", "1^알림 중단 화면부터 만들어 주세요", "1^마무리까지 부탁드립니다"])
    fun keepsConditionOfGoal(comments: String) = listOf(server, agent).forEach { question ->
        val actual: String = read(question, listOf(question), comments)
        assertTrue(actual.startsWith("option 1 + "), actual)
    }

    @ParameterizedTest
    @DisplayName("이미 끝난 질문을 가리키는 말은 답에 남긴다")
    @ValueSource(strings = ["Q12 1^Q11과 같은 방식으로 해 주세요", "1^Q11의 답변대로 이름을 맞춰 주세요"])
    fun keepsReferenceToFormer(comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments, former = listOf(inquiry(11, listOf("이것", "저것"), closedAt = askedAt.minusSeconds(60))))
        assertTrue(actual.startsWith("option 1 + Q11"), actual)
    }

    @Test
    @DisplayName("이미 끝난 질문에 적은 내용을 답에서 뺐으면 알린다")
    fun tellsOmittedFormer() {
        val former: List<Inquiry> = listOf(inquiry(11, listOf("이것", "저것"), closedAt = askedAt.minusSeconds(60)))
        val answer = answerOf(choosing, listOf(choosing), "Q11 2^Q12 1", former) as WrittenAnswer.Given
        assertEquals("이미 끝난 질문(Q11)에 적은 내용은 반영하지 않았습니다.", answer.omission)
        assertTrue("Q11)은 이미 끝났습니다" in read(choosing, listOf(choosing), "Q11은 2번", former))
    }

    // ---- 정상 동작을 확인한 항목

    @ParameterizedTest
    @DisplayName("뜻이 분명하지 않은 문장은 선택지로 저장하지 않는다")
    @CsvSource(
        delimiter = '|',
        value = [
            "2번이 가장 나쁩니다|text 2번이 가장 나쁩니다",
            "1번 반대|text 1번 반대",
            "1번?|text 1번?",
            "1번 또는 2번|text 1번 또는 2번",
            "1, 2번 둘 다|text 1, 2번 둘 다",
            "1번^2번|refused",
            "1. 모든 화면을 고칩니다.^2. 로그인 화면만 고칩니다.|refused",
            "1 / 고치지 않습니다.|option 3",
            "Q12^1|option 1",
            "1번이요!|option 1",
        ],
    )
    fun readsPlainWords(comments: String, expected: String) = assertEquals(expected, read(choosing, listOf(choosing), comments).let { if (it.startsWith("refused")) "refused" else it })

    private fun assertNotOption(number: Int, comments: String) {
        val actual: String = read(choosing, listOf(choosing), comments)
        assertFalse(actual.startsWith("option $number"), "저장된 답: $actual")
    }

    private fun read(question: Inquiry, open: List<Inquiry>, comments: String, former: List<Inquiry> = emptyList()): String = describe(answerOf(question, open, comments, former))

    private fun answerOf(question: Inquiry, open: List<Inquiry>, comments: String, former: List<Inquiry> = emptyList()): WrittenAnswer {
        val remarks: List<Remark> = comments.split(" / ").mapIndexed { index, text ->
            val author: String = listOf("kim", "lee").find { text.startsWith("$it:") } ?: "octo"
            remark(index, author, text.removePrefix("$author:").replace('^', '\n'))
        }
        return WrittenAnswer.of(question, open, remarks, decider = "octo", former)
    }

    private fun remark(index: Int, author: String, text: String) = Remark("https://github.test/issues/3#issuecomment-$index", IssueAuthor(author, "OWNER"), text, askedAt.plusSeconds(index + 1L))

    private fun describe(answer: WrittenAnswer): String = when (answer) {
        WrittenAnswer.None -> "none"
        is WrittenAnswer.Unusable -> "refused ${answer.reason}"
        is WrittenAnswer.Given -> when (val choice: InquiryChoice = answer.choice) {
            is InquiryChoice.Option -> "option ${choice.number}${choice.addition?.let { " + $it" }.orEmpty()}"
            is InquiryChoice.Text -> "text ${choice.text}"
        }.replace('\n', '^')
    }

    // GoalAdvancer가 멈추라는 답으로 보는지.
    private fun isStop(question: Inquiry, answer: WrittenAnswer): Boolean {
        val choice: InquiryChoice = (answer as? WrittenAnswer.Given)?.choice ?: return false
        return GoalObstacle.isStop(GoalAnswer(question.content.question, question.textOf(choice), isOpen = false, chosen = (choice as? InquiryChoice.Option)?.let { question.content.options[it.number - 1] }))
    }

    private val server: Inquiry = checkNotNull(GoalObstacle.ROUND_LIMIT.ask("배경").ask).let { inquiry(15, it.options, subject = InquirySubject.Goal("gol_1"), text = it.question) }
    private val agent: Inquiry = inquiry(16, listOf("A안으로 한다", "B안으로 한다"), subject = InquirySubject.Goal("gol_1"), text = "어느 방식으로 할까요?")

    private fun inquiry(id: Long, options: List<String>, closedAt: Instant? = null, subject: InquirySubject = InquirySubject.OfTask(TaskId("tsk_1")), text: String = "무엇으로 할까요?") = Inquiry(
        InquiryId(id), subject, attemptId = null, RepositoryRef("octo/sample"), 3, InquiryContent.of(text, options = options),
        if (closedAt == null) InquiryStatus.OPEN else InquiryStatus.WITHDRAWN, answer = null, askedAt, closedAt = closedAt,
    )
}
