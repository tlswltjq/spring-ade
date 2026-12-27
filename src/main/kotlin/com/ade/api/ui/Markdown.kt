package com.ade.api.ui

import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlNodeRendererContext
import org.commonmark.renderer.html.HtmlRenderer
import org.commonmark.renderer.html.HtmlWriter

// agent가 쓴 Markdown을 화면에 그린 것. 그린 것이 원문과 다르게 보일 수 있어 원문도 함께 보여 준다(markdown.html).
class RenderedText(
    val source: String,
    // 그대로 화면에 넣어도 되는 HTML. 그리지 않았으면 없고, 원문만 보여 준다.
    val html: String?,
    // 길어서 접어 둘 때 대신 보여 줄 앞부분. 접을 만큼 길지 않으면 없다.
    val excerpt: String?,
) {
    val length: String get() = number(source.length.toLong())

    companion object {
        private const val LONG_LENGTH = 1500
        private const val LONG_LINES = 30
        private const val EXCERPT_LENGTH = 160
        private val BLANKS = Regex("\\s+")

        fun of(source: String): RenderedText {
            val isLong: Boolean = source.length > LONG_LENGTH || source.lineSequence().count() > LONG_LINES
            val start: String = source.take(EXCERPT_LENGTH * 2).trim().replace(BLANKS, " ")
            val excerpt: String = if (start.length <= EXCERPT_LENGTH) start else start.take(EXCERPT_LENGTH).dropLastWhile { it.isHighSurrogate() } + "…"
            return RenderedText(source, Markdown.render(source), marked(excerpt).takeIf { isLong })
        }

        // 글의 차례를 뒤집거나 보이지 않는 글자. 화면에서 다르게 읽히게 할 수 있어 있던 자리를 보인다. 원문에는 그대로 둔다.
        private val HIDDEN = Regex("[\\u202A-\\u202E\\u2066-\\u2069\\x{E0000}-\\x{E007F}]+")

        fun marked(text: String): String = HIDDEN.replace(text, "⟦숨은 글자⟧")
    }
}

// Markdown을 HTML로 바꾼다. agent는 저장소와 이슈에서 읽은 글을 옮겨 적을 수 있어 아무나 쓴 글로 보고 그린다.
// - 글에 든 HTML은 글자로 보인다.
// - http와 https가 아닌 주소는 link로 만들지 않고 글자로 보인다.
// - 그림은 불러오지 않고 link로 바꾼다. 화면을 여는 것만으로 밖에 요청하지 않는다.
// - id와 class를 만들지 않는다. 화면의 것과 섞이지 않는다.
private object Markdown {
    // 짧은 글로도 결과를 아주 크게 만들 수 있다(예: 칸이 많은 표, 긴 주소를 되풀이해 가리키기). 넘으면 원문만 보여 준다.
    private const val MAX_LENGTH = 100_000
    private const val MAX_CELLS = 50_000L
    private const val MAX_HTML_LENGTH = 1_000_000

    private const val MAX_BLOCK_DEPTH = 30
    private const val MAX_INLINE_DEPTH = 30

    // 표의 머리와 몸을 나누는 줄에 들 수 있는 글자.
    private val TABLE_RULE = Regex("[|:\\- \\t]{2,}+")

    private val PARSER: Parser = Parser.builder().extensions(listOf(TablesExtension.create())).maxOpenBlockParsers(MAX_BLOCK_DEPTH).maxInlineNesting(MAX_INLINE_DEPTH).build()

    private val RENDERER: HtmlRenderer = HtmlRenderer.builder()
        .extensions(listOf(TablesExtension.create()))
        .escapeHtml(true)
        // GitHub의 댓글처럼 줄을 바꾼 곳에서 바꾼다.
        .softbreak("<br />\n")
        .attributeProviderFactory { CodeAttributes }
        .nodeRendererFactory { SafeNodes(it) }
        .build()

    // 그리지 않기로 했으면 null이다.
    fun render(source: String): String? {
        if (source.length > MAX_LENGTH || countCells(source) > MAX_CELLS) return null
        val output = LimitedOutput(MAX_HTML_LENGTH)
        return try {
            RENDERER.render(PARSER.parse(RenderedText.marked(source)), output)
            output.toString()
        } catch (_: OutputTooLongException) {
            null
        }
    }

    // 표는 몸의 줄마다 머리만큼 칸을 채운다. 나올 수 있는 가장 많은 칸을 센다.
    private fun countCells(source: String): Long {
        val columns: Int = TABLE_RULE.findAll(source).maxOfOrNull { rule -> rule.value.count { it == '|' } } ?: 0
        return if (columns == 0) 0 else (columns + 1L) * source.lineSequence().count()
    }
}

private class OutputTooLongException : RuntimeException()

private class LimitedOutput(
    private val limit: Int,
) : Appendable {
    private val written = StringBuilder()

    override fun append(text: CharSequence?): Appendable = also { written.append(text) }.checked()

    override fun append(text: CharSequence?, start: Int, end: Int): Appendable = also { written.append(text, start, end) }.checked()

    override fun append(character: Char): Appendable = also { written.append(character) }.checked()

    override fun toString(): String = written.toString()

    private fun checked(): Appendable = if (written.length > limit) throw OutputTooLongException() else this
}

// code block의 언어를 class로 적지 않는다.
private object CodeAttributes : AttributeProvider {
    override fun setAttributes(node: Node, tagName: String, attributes: MutableMap<String, String>) {
        if (node is FencedCodeBlock) attributes.remove("class")
    }
}

private class SafeNodes(
    private val context: HtmlNodeRendererContext,
) : NodeRenderer {
    private val html: HtmlWriter = context.writer

    override fun getNodeTypes(): Set<Class<out Node>> = setOf(Heading::class.java, Link::class.java, Image::class.java)

    override fun render(node: Node) = when (node) {
        is Heading -> renderHeading(node)
        is Link -> renderLink(node)
        is Image -> renderImage(node)
        else -> error("맡지 않은 것이다: $node")
    }

    // 화면의 제목(h1~h3)보다 늘 아래다.
    private fun renderHeading(heading: Heading) {
        val tag = "h${minOf(heading.level + PAGE_LEVELS, 6)}"
        html.line()
        html.tag(tag)
        renderChildren(heading)
        html.tag("/$tag")
        html.line()
    }

    private fun renderLink(link: Link) {
        val address: String = link.destination
        val isOpenable: Boolean = isWeb(address)
        if (isOpenable) html.tag("a", attributesOf(address))
        renderChildren(link)
        if (isOpenable) return html.tag("/a")
        // 저장소의 파일을 가리키는 것이 많다. 어디인지는 보인다.
        val text: String = plainText(link)
        if (address.isNotEmpty() && address != text && address != "mailto:$text") html.text(" ($address)")
    }

    private fun renderImage(image: Image) {
        val address: String = image.destination
        val label: String = "그림: ${plainText(image).ifBlank { address }}"
        when {
            // link 안에 link를 넣을 수 없다.
            isInLink(image) -> html.text(label)
            isWeb(address) -> {
                html.tag("a", attributesOf(address))
                html.text(label)
                html.tag("/a")
            }
            else -> html.text(if (address.isEmpty() || address in label) label else "$label ($address)")
        }
    }

    private fun isInLink(node: Node): Boolean = generateSequence(node.parent) { it.parent }.any { it is Link && isWeb(it.destination) }

    // commonmark가 &#115; 같은 표시를 푼 뒤의 주소다.
    private fun isWeb(address: String): Boolean = WEB.matches(address)

    private fun attributesOf(address: String): Map<String, String> = linkedMapOf("href" to context.encodeUrl(address), "target" to "_blank", "rel" to "noreferrer nofollow")

    private fun renderChildren(parent: Node) = generateSequence(parent.firstChild) { it.next }.forEach { context.render(it) }

    private fun plainText(node: Node): String {
        val text = StringBuilder()
        node.accept(
            object : AbstractVisitor() {
                override fun visit(node: Text) {
                    text.append(node.literal)
                }
                override fun visit(node: Code) {
                    text.append(node.literal)
                }
                override fun visit(node: HtmlInline) {
                    text.append(node.literal)
                }
                override fun visit(node: SoftLineBreak) {
                    text.append(' ')
                }
                override fun visit(node: HardLineBreak) {
                    text.append(' ')
                }
            },
        )
        return text.toString()
    }

    companion object {
        private const val PAGE_LEVELS = 3
        private val WEB = Regex("https?://[^\\s\\p{Cntrl}]+", RegexOption.IGNORE_CASE)
    }
}
