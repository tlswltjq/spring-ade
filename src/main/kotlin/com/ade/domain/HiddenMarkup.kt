package com.ade.domain

import java.util.regex.Matcher
import java.util.regex.Pattern
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node
import org.commonmark.node.Text

// 외부인의 글을 사람이 승인할 때, 승인하는 사람이 GitHub의 화면에서 볼 수 없는 것을 뺀다. visibleText보다 많이 뺀다.
// HTML의 태그, 이미지, 링크의 제목, 글자가 없는 링크, 링크의 정의, 가리키는 데가 없는 각주, code block의 언어 뒤에 적은 글이다. 링크의 주소, 수식과 Mermaid 안에서 숨긴 글은 남는다.
fun String.withoutHiddenMarkup(): String {
    val text: String = visibleText()
    return HiddenMarkup(text).also { MARKDOWN.parse(text).accept(it) }.removed()
}

private class HiddenMarkup(
    private val source: String,
) : AbstractVisitor() {
    private val edits: MutableList<Edit> = mutableListOf()
    private val footnotes: MutableList<FootnoteDefinition> = mutableListOf()
    private val referenced: MutableSet<String> = mutableSetOf()

    // 닫지 않은 태그가 있으면 어디까지 숨었는지 알 수 없어, 그 뒤를 모두 뺀다.
    private var end: Int = source.length

    fun removed(): String {
        footnotes.filter { it.label.lowercase() !in referenced }.forEach { remove(it) }
        val visible = StringBuilder()
        var position = 0
        edits.sortedBy { it.start }.filter { it.start < end }.forEach {
            // 이미 뺀 것 안에 있으면 건너뛴다.
            if (it.start >= position) visible.append(source, position, it.start).append(it.replacement)
            position = maxOf(position, it.end)
        }
        if (position < end) visible.append(source, position, end)
        return visible.toString()
    }

    override fun visit(definition: LinkReferenceDefinition) = remove(definition)

    override fun visit(image: Image) = remove(image)

    override fun visit(htmlInline: HtmlInline) = remove(htmlInline)

    override fun visit(htmlBlock: HtmlBlock) {
        val blockEnd: Int = endOf(htmlBlock) ?: return
        val tag: Matcher = TAG.matcher(source).region(checkNotNull(startOf(htmlBlock)), blockEnd)
        while (tag.find()) {
            if (tag.group("open") != null) {
                end = minOf(end, tag.start())
                return
            }
            edits += Edit(tag.start(), tag.end())
        }
    }

    // 주소만 남긴다. 따로 정의한 주소도 여기에 적는다.
    override fun visit(link: Link) {
        val start: Int = startOf(link) ?: return
        val linkEnd: Int = endOf(link) ?: return
        if (source[start] != '[') return
        if (!hasText(link)) return remove(link)
        edits += Edit(link.lastChild?.let { endOf(it) } ?: return remove(link), linkEnd, "](${link.destination})")
        visitChildren(link)
    }

    override fun visit(block: FencedCodeBlock) {
        val line = block.sourceSpans.firstOrNull() ?: return
        val lineEnd: Int = line.inputIndex + line.length
        val fence: Matcher = FENCE.matcher(source).region(line.inputIndex, lineEnd)
        if (fence.lookingAt() && fence.end() < lineEnd) edits += Edit(fence.end(), lineEnd)
    }

    // 각주끼리만 가리키는 것은 화면에 나오지 않는다.
    override fun visit(block: CustomBlock) {
        if (block is FootnoteDefinition) footnotes += block
        visitChildren(block)
    }

    override fun visit(node: CustomNode) {
        if (node is FootnoteReference && generateSequence(node.parent) { it.parent }.none { it is FootnoteDefinition }) referenced += node.label.lowercase()
        visitChildren(node)
    }

    private fun hasText(node: Node): Boolean = generateSequence(node.firstChild) { it.next }.any {
        when (it) {
            is Text -> it.literal.isNotBlank()
            is Code -> it.literal.isNotBlank()
            is Image -> false
            else -> hasText(it)
        }
    }

    private fun remove(node: Node) {
        edits += Edit(startOf(node) ?: return, endOf(node) ?: return)
    }

    private fun startOf(node: Node): Int? = node.sourceSpans.firstOrNull()?.inputIndex

    private fun endOf(node: Node): Int? = node.sourceSpans.lastOrNull()?.let { it.inputIndex + it.length }

    private class Edit(val start: Int, val end: Int, val replacement: String = "")

    companion object {
        // browser와 똑같이 읽히는 태그만 하나씩 뺀다. 나머지는 어디서 끝나는지 browser마다 다르게 볼 수 있어 닫지 않은 것(open)으로 본다.
        private val TAG: Pattern = Pattern.compile(
            """<[A-Za-z][A-Za-z0-9-]*+(?:\s++[A-Za-z_:][A-Za-z0-9:._-]*+(?:\s*+=\s*+(?:[^\s"'=<>`]++|'[^']*+'|"[^"]*+"))?+)*+\s*+/?>|</[A-Za-z][A-Za-z0-9-]*+\s*+>|<[!?][^>]*+>|</[^A-Za-z>][^>]*+>|(?<open><[A-Za-z/!?])""",
        )
        private val FENCE: Pattern = Pattern.compile("""[ \t]*+(?:`++|~++)[ \t]*+[^\s]*+""")
    }
}
