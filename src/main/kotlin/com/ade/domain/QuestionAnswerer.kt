package com.ade.domain

import com.ade.storage.AnalysisRepository
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant

// 분석이 물은 것에 사람의 답을 적는다. 처음 한 번만 적는다. 이미 맡긴 제안의 지시에 답이 들어 있어, 바꾸면 제안마다 답이 달라진다.
// 같은 답을 다시 보내면 그대로 두고, 다르게 답하면 QuestionAlreadyAnsweredException이다.
@Component
class QuestionAnswerer(
    private val analysisReader: AnalysisReader,
    private val analysisRepository: AnalysisRepository,
    private val clock: Clock,
) {
    // option은 선택지의 번호다. text는 고른 선택지에 덧붙인 말이고, 고르지 않았으면 그것이 답이다. 적어도 하나는 있다.
    fun answer(id: AnalysisId, number: Int, option: Int?, text: String?) {
        val question: Question = find(id, number).question
        val answer: String = if (option == null) checkNotNull(text) else AnswerText.join(question.options.getOrNull(option - 1) ?: throw QuestionNotFoundException(), text)
        if (answer.length > Answer.MAX_LENGTH) throw QuestionAnswerTooLongException()
        if (analysisRepository.answer(id, number, Answer(answer, Instant.now(clock)))) return
        if (find(id, number).answer?.text != answer) throw QuestionAlreadyAnsweredException()
    }

    private fun find(id: AnalysisId, number: Int): QuestionRecord =
        analysisReader.read(id).questions.find { it.number == number } ?: throw QuestionNotFoundException()
}
