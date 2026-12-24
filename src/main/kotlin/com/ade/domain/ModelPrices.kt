package com.ade.domain

import java.math.BigDecimal
import java.math.RoundingMode

// 모델의 token당 가격. 설정 ade.model-prices에서 만든다(AdeConfiguration).
class ModelPrices(
    private val byModel: Map<String, ModelPrice>,
) {
    fun find(model: String): ModelPrice? = byModel[model]
}

// token 100만 개의 가격. 단위는 달러다.
class ModelPrice(
    val input: BigDecimal,
    val output: BigDecimal,
    val cacheRead: BigDecimal,
    // 가장 짧게 남는 cache에 쓰는 가격. Claude는 5분, OpenAI는 30분이다.
    val cacheWrite: BigDecimal,
) {
    init {
        require(listOf(input, output, cacheRead, cacheWrite).all { it.signum() > 0 }) { "ade.model-prices의 가격은 0보다 커야 합니다." }
    }

    // DB의 금액 column에 맞춰 올림한다.
    fun costOf(usage: ModelUsage): BigDecimal =
        (input * usage.inputTokens.toBigDecimal() + output * usage.outputTokens.toBigDecimal() +
            cacheRead * usage.cacheReadTokens.toBigDecimal() + cacheWrite * usage.cacheWriteTokens.toBigDecimal())
            .divide(MILLION, USD_SCALE, RoundingMode.UP)

    companion object {
        private val MILLION = BigDecimal(1_000_000)
        private const val USD_SCALE = 6
    }
}
