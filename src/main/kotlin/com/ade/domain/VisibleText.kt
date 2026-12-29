package com.ade.domain

import java.util.BitSet
import java.util.regex.Matcher
import java.util.regex.Pattern
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

// GitHub의 화면에 보이지 않는 HTML 주석과 글자를 뺀다. 남의 글을 옮겨 붙인 사람이 모르는 지시가 agent에 넘어가지 않게 한다.
// 숨길 수 있는 곳을 모두 찾지는 못한다. 링크의 주소, HTML의 속성, <?나 <!로 시작하는 다른 표시에 적은 글과, 표에서 칸을 넘는 ` 사이의 주석은 남는다.
fun String.visibleText(): String {
    val comments = HiddenComments(this)
    PARSER.parse(this).accept(comments)
    return comments.removed().withoutTagCharacters()
}

// 글자마다 화면에 보이지 않는 짝이 있어, 보이지 않는 문장을 적는 데 쓰인다(U+E0000~U+E007F).
fun String.withoutTagCharacters(): String = replace(TAG_CHARACTERS, "")

// 화면에 보이지 않거나 글의 방향을 바꾸는 글자를 모두 뺀다. 이어진 emoji는 나뉘어 보일 수 있다. 줄바꿈과 tab은 남긴다.
fun String.withoutInvisibleCharacters(): String = replace("\r\n", "\n").replace(LINE_BREAKS, "\n").replace(INVISIBLE_CHARACTERS, "")

// 그대로 두면 GitHub가 화면에서 지우는 것을 글자로 보이게 한다. HTML 태그("List<String>"의 <String>도 태그로 읽힌다)와 그 속성, 쓰지 않는 링크와 각주의 정의가 그렇다. code 안의 것은 원래 보이므로 그대로 둔다.
fun String.showingHiddenMarkup(): String {
    var text: String = this
    // 태그를 글자로 바꾸면 그 안에 있던 것이 새로 태그로 읽힐 수 있다.
    repeat(MAX_MARKUP_PASSES) {
        val document: Node = PARSER.parse(text)
        val markup = HiddenMarkup(ShownFootnotes().also { document.accept(it) }.definitions())
        document.accept(markup)
        if (markup.positions.isEmpty()) return text
        text = markup.escape(text)
    }
    return text.replace("<", "&lt;")
}

// GitHub가 보이지 않는 글자로 바꾸는 표현("&#8203;", "&zwj;")을 적힌 그대로 보이게 한다. code 안의 것은 원래 적힌 그대로 보이므로 바꾸지 않는다.
fun String.showingInvisibleEntities(): String {
    if (!ENTITY.containsMatchIn(this)) return this
    val code = CodeSpans(length)
    PARSER.parse(this).accept(code)
    return replace(ENTITY) { entity ->
        val shown: String = (PARSER.parse(entity.value).firstChild?.firstChild as? Text)?.literal.orEmpty()
        if (code.contains(entity.range.first) || shown == shown.withoutInvisibleCharacters()) entity.value else "&amp;${entity.value.drop(1)}"
    }
}

// code 안의 것을 filler로 바꾼다. GitHub는 거기에 적은 이슈 번호를 링크로 만들지 않는다. 줄바꿈은 남긴다.
fun String.withoutCode(filler: Char): String {
    val code = CodeSpans(length)
    PARSER.parse(this).accept(code)
    return String(CharArray(length) { if (code.contains(it) && this[it] != '\n') filler else this[it] })
}

// 제목처럼 한 줄에 적을 글. 줄을 바꾸면 그 뒤가 prompt의 다른 절처럼 보인다.
fun String.onOneLine(): String = withoutInvisibleCharacters().replace('\n', ' ')

private class CodeSpans(length: Int) : AbstractVisitor() {
    private val positions = BitSet(length)

    override fun visit(code: Code) = add(code)

    override fun visit(fencedCodeBlock: FencedCodeBlock) = add(fencedCodeBlock)

    override fun visit(indentedCodeBlock: IndentedCodeBlock) = add(indentedCodeBlock)

    fun contains(position: Int): Boolean = positions[position]

    private fun add(node: Node) = node.sourceSpans.forEach { positions.set(it.inputIndex, it.inputIndex + it.length) }
}

// 글에서 쓰는 각주를 찾는다. 이름이 같은 것이 여럿이면 처음 것만 보인다.
private class ShownFootnotes : AbstractVisitor() {
    private val definitions: MutableMap<String, FootnoteDefinition> = mutableMapOf()
    private val used: MutableSet<String> = linkedSetOf()

    // 각주의 안에서만 쓰는 각주는, 그 각주를 쓸 때만 보인다.
    override fun visit(customBlock: CustomBlock) {
        if (customBlock is FootnoteDefinition) definitions.putIfAbsent(customBlock.label.lowercase(), customBlock) else visitChildren(customBlock)
    }

    override fun visit(customNode: CustomNode) {
        if (customNode is FootnoteReference) used += customNode.label.lowercase()
        visitChildren(customNode)
    }

    // 그림의 대체 글은 보이지 않는다.
    override fun visit(image: Image) = Unit

    fun definitions(): Set<Node> {
        val shown: MutableSet<Node> = mutableSetOf()
        while (true) {
            val next: List<FootnoteDefinition> = used.mapNotNull { definitions[it] }.filter { shown.add(it) }
            if (next.isEmpty()) return shown
            next.forEach { visitChildren(it) }
        }
    }
}

private class HiddenMarkup(
    // 글에서 쓰는 각주(ShownFootnotes).
    private val footnotes: Set<Node>,
) : AbstractVisitor() {
    // 글자로 보이게 할 표시("<"와 "[")가 들어 있는 자리.
    val positions: MutableList<IntRange> = mutableListOf()

    override fun visit(htmlBlock: HtmlBlock) = add(htmlBlock)

    override fun visit(htmlInline: HtmlInline) = add(htmlInline)

    override fun visit(linkReferenceDefinition: LinkReferenceDefinition) = add(linkReferenceDefinition)

    // 쓰는 각주는 글의 맨 아래에 보인다. 각주의 안에도 태그가 있을 수 있어 여는 표시만 넣는다.
    override fun visit(customBlock: CustomBlock) {
        if (customBlock is FootnoteDefinition && customBlock !in footnotes) customBlock.sourceSpans.firstOrNull()?.let { positions += it.inputIndex..it.inputIndex }
        visitChildren(customBlock)
    }

    private fun add(node: Node) {
        node.sourceSpans.mapTo(positions) { it.inputIndex until it.inputIndex + it.length }
    }

    fun escape(text: String): String = buildString {
        var position = 0
        positions.sortedBy { it.first }.forEach { range ->
            if (range.first < position) return@forEach
            append(text, position, range.first)
            append(text.substring(range).replace("<", "&lt;").replace("[", "\\["))
            position = range.last + 1
        }
        append(text, position, text.length)
    }
}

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

// 줄을 바꾸는 다른 글자들. 화면에서는 보이지 않는다.
private val LINE_BREAKS = Regex("[\\r\\x{85}\\x{2028}\\x{2029}]")

// 제어 문자(Cc), 서식 문자(Cf. 폭이 없는 글자, 글의 방향, tag), 폭이 없거나 빈칸으로 보이는 한글 채움 문자, 앞 글자의 모양을 고르는 문자(variation selector), 점이 없는 점자, 글꼴마다 달라 보이지 않을 수 있는 글자(사용자 정의 영역, 자리만 차지하는 글자)다.
private val INVISIBLE_CHARACTERS = Regex("[\\p{Cc}\\p{Cf}\\x{034F}\\x{115F}\\x{1160}\\x{17B4}\\x{17B5}\\x{180B}-\\x{180F}\\x{2800}\\x{3164}\\x{FFA0}\\x{FE00}-\\x{FE0F}\\x{E0000}-\\x{E0FFF}\\p{Co}\\x{FFFC}\\x{16FE4}\\x{1D159}&&[^\\n\\t]]")

// 앞에 \\를 적은 것은 이미 글자로 보인다.
private val ENTITY = Regex("(?<!(?<!\\\\)(?:\\\\\\\\){0,20}\\\\)&(?:#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[A-Za-z][A-Za-z0-9]{1,31});")

private const val MAX_MARKUP_PASSES = 5

private val TAG_CHARACTERS = Regex("[\\x{E0000}-\\x{E007F}]")
