package com.ade.domain

import java.util.regex.Matcher
import java.util.regex.Pattern
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Node
import org.commonmark.node.SourceSpan
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

// GitHub의 화면에 보이지 않는 HTML 주석과 글자를 뺀다. 남의 글을 옮겨 붙인 사람이 모르는 지시가 agent에 넘어가지 않게 한다.
// 숨길 수 있는 곳을 모두 찾지는 못한다. 링크의 주소, HTML의 속성, <?나 <!로 시작하는 다른 표시에 적은 글과, 표에서 칸을 넘는 ` 사이의 주석은 남는다.
fun String.visibleText(): String {
    val comments = HiddenComments(this)
    PARSER.parse(this).accept(comments)
    return comments.removed().withoutTagCharacters()
}

// 글자마다 화면에 보이지 않는 짝이 있어, 보이지 않는 문장을 적는 데 쓰인다(U+E0000~U+E007F의 태그 글자, U+E0100부터의 이형 글자 선택자).
fun String.withoutTagCharacters(): String = replace(TAG_CHARACTERS, "")

// 주석인지 code나 글자인지는 Markdown을 해석해야 안다. HTML로 읽힌 곳에서만 주석을 찾는다.
private class HiddenComments(
    private val source: String,
) : AbstractVisitor() {
    private val visible = StringBuilder()

    // 여기까지는 visible에 옮겼거나 숨긴 것이다.
    private var position = 0

    // 닫지 않은 주석은 문단이 바뀌어도 다음 HTML에서 닫을 때까지 이어진다.
    private var open = false

    override fun visit(htmlBlock: HtmlBlock) = read(htmlBlock)

    override fun visit(htmlInline: HtmlInline) = read(htmlInline)

    fun removed(): String {
        if (!open) visible.append(source, position, source.length)
        return visible.toString()
    }

    private fun read(html: Node) {
        val spans: List<SourceSpan> = html.sourceSpans
        if (spans.isEmpty()) return
        val end: Int = spans.last().let { it.inputIndex + it.length }
        var index: Int = spans.first().inputIndex
        while (true) {
            val mark: Matcher = (if (open) CLOSE else OPEN).matcher(source).region(index, end)
            if (!mark.find()) return
            index = mark.end()
            if (open) {
                position = index
                open = false
            } else {
                visible.append(source, position, mark.start())
                position = index
                open = mark.group("empty") == null
            }
        }
    }

    companion object {
        // <!-->와 <!--->는 바로 닫힌 빈 주석이다.
        private val OPEN: Pattern = Pattern.compile("<!--(?<empty>-?>)?")
        private val CLOSE: Pattern = Pattern.compile("--!?>")
    }
}

private val PARSER: Parser = Parser.builder()
    // 각주 안의 주석은 이것이 있어야 HTML로 읽힌다.
    // 표의 확장은 쓰지 않는다. \|가 있으면 자리를 틀리게 알려 주고, 짧은 글로도 memory를 다 쓰게 만들 수 있다.
    .extensions(listOf(FootnotesExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .build()

private val TAG_CHARACTERS = Regex("[\\x{E0000}-\\x{E0FFF}]")
