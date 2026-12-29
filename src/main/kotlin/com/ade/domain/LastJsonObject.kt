package com.ade.domain

import java.io.CharArrayReader
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 모델의 응답에서 답으로 적은 JSON을 찾는다.
// 앞뒤에 다른 글이나 code block의 표시가 있어도 되도록, 온전한 객체 가운데 마지막 것을 찾는다. 안에 든 객체는 따로 세지 않는다. "{}"는 코드를 옮긴 글로 본다.
fun JsonMapper.findLastObject(response: String): JsonNode? {
    val characters: CharArray = response.toCharArray()
    var found: JsonNode? = null
    var start: Int = response.indexOf('{')
    while (start >= 0) {
        val end: Int? = try {
            // 객체가 끝나는 곳까지만 읽는다. 뒤에 무엇이 있는지는 상관없다.
            createParser(CharArrayReader(characters, start, characters.size - start)).use { parser: JsonParser ->
                val json: JsonNode = parser.readValueAsTree()
                if (!json.isEmpty) found = json
                start + parser.currentLocation().charOffset.toInt()
            }
        } catch (_: JacksonException) {
            null
        }
        start = response.indexOf('{', end ?: (start + 1))
    }
    return found
}
