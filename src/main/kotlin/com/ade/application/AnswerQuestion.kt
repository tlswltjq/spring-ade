package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.QuestionAnswerer
import org.springframework.stereotype.Service

// 기능: 분석이 물은 것에 답한다. 답은 그 분석의 제안을 맡길 때 지시에 붙는다.
@Service
class AnswerQuestion(
    private val questionAnswerer: QuestionAnswerer,
) {
    fun execute(id: AnalysisId, number: Int, option: Int?, text: String?) = questionAnswerer.answer(id, number, option, text)
}
