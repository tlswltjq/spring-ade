package com.ade.domain

// GitHub의 화면에 보이지 않는 글을 뺀다. 남의 글을 옮겨 붙인 사람이 모르는 지시가 agent에 넘어가지 않게 한다.
// Markdown을 다 해석하지는 않는다. code인지 분명하지 않은 곳의 HTML 주석은 뺀다.
fun String.visibleText(): String = HIDDEN_OR_CODE.replace(this) { if (it.groups["code"] == null) "" else it.value }.replace(TAG_CHARACTERS, "")

// code 안의 주석은 화면에 보이므로 code를 먼저 찾아 건너뛴다. 닫지 않은 code block은 글의 끝까지다.
// 줄의 처음에서 연 주석을 닫지 않으면 GitHub는 글의 끝까지 보여 주지 않는다. 줄 가운데에서 열고 닫지 않은 것은 글자로 보인다.
private val HIDDEN_OR_CODE = Regex(
    """(?<code>^ {0,3}(?<fence>`{3,})[^`\n]*$[\s\S]*?(?:^ {0,3}\k<fence>`*[ \t]*$|\z)|""" +
        """^ {0,3}(?<tilde>~{3,}).*$[\s\S]*?(?:^ {0,3}\k<tilde>~*[ \t]*$|\z)|""" +
        """`[^`\n]+`)|""" +
        """<!--[\s\S]*?-->|^ {0,3}<!--[\s\S]*\z""",
    RegexOption.MULTILINE,
)

// 글자마다 화면에 보이지 않는 짝이 있어, 보이지 않는 문장을 적는 데 쓰인다(U+E0000~U+E007F).
private val TAG_CHARACTERS = Regex("[\\x{E0000}-\\x{E007F}]")
