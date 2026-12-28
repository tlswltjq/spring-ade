package com.ade.domain

import com.ade.FakeGitHubPictures
import com.ade.TestClock
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class PictureCollectorTest {
    private val gitHub = FakeGitHubPictures()
    private val clock = TestClock()
    private val collector = PictureCollector(gitHub, clock)

    @Test
    @DisplayName("글에 그림이 없으면 GitHub를 부르지 않고 글을 그대로 둔다")
    fun skipsTextWithoutPictures() {
        val attached: AttachedPictures = collect("![그림](https://example.com/a.png) https://github.com/user-attachments/files/1/log.txt https://github.com/user-attachments/assets/1")

        assertEquals("글", attached.describeAfter("글"))
        assertTrue(attached.pictures.isEmpty() && gitHub.located.isEmpty())
    }

    @Test
    @DisplayName("글에 나온 차례대로 한 번씩 받아 번호를 붙인다. 옛 모양의 주소도 읽는다")
    fun collectsInOrder() {
        gitHub.contents += mapOf(id(1) to PNG, id(2) to JPEG, id(3) to WEBP)

        val attached: AttachedPictures = collect("""<img width="10" src="${link(2)}" /> ![a](https://github.com/octo/sample/assets/123/${id(1).uppercase()}) ${link(2)} ${link(3)}""")

        assertEquals(listOf("그림 1 JPEG", "그림 2 PNG", "그림 3 WEBP"), attached.pictures.map { "${it.label} ${it.type}" })
        val prompt: String = attached.describeAfter("글")
        assertTrue(prompt.startsWith("글\n\n# 글에 붙은 그림\n") && "\n1. ${link(2)}\n2. https://github.com/octo/sample/assets/123/${id(1).uppercase()}\n3. ${link(3)}\n" in prompt, prompt)
        assertFalse("넘기지 못했다" in prompt)
        assertEquals(listOf<Pair<Int, Int?>>(12 to 3), gitHub.located)
    }

    @Test
    @DisplayName("넘기지 못한 그림은 까닭을 적고 나머지는 넘긴다. 받는 것은 두 번 해 본다")
    fun explainsMissing() {
        gitHub.contents += mapOf(id(1) to PNG, id(2) to "<svg/>".toByteArray(), id(3) to PNG.copyOf(7_000_001), id(4) to PNG, id(6) to PNG)
        val tries: MutableList<String> = mutableListOf()
        gitHub.onDownload = {
            tries += it
            check(it != id(4) && (it != id(6) || tries.count { tried -> tried == it } == 2)) { "연결이 끊겼다" }
        }

        val attached: AttachedPictures = collect((1..6).joinToString(" ") { link(it) })

        assertEquals(2, attached.pictures.size)
        val prompt: String = attached.describeAfter("글")
        listOf(
            "1. ${link(1)}", "2. ${link(6)}", "- ${link(2)}: PNG, JPEG, GIF, WebP가 아니다", "- ${link(3)}: 7MB가 넘는다", "- ${link(4)}: GitHub에서 받지 못했다",
            "- ${link(5)}: 이 작업의 이슈와 PR에서 찾지 못했다",
        ).forEach { assertTrue("$it\n" in prompt, "$it\n$prompt") }
    }

    @Test
    @DisplayName("장수, 모두 더한 크기, 받는 시간에 상한이 있다")
    fun limitsAmount() {
        (1..12).forEach { gitHub.contents[id(it)] = PNG }
        val many: AttachedPictures = collect((1..12).joinToString(" ") { link(it) })
        assertEquals(10, many.pictures.size)
        assertTrue("- ${link(12)}: 한 번에 10장까지만 넘긴다" in many.describeAfter(""))

        (1..3).forEach { gitHub.contents[id(it)] = PNG.copyOf(7_000_000) }
        val large: AttachedPictures = collect((1..4).joinToString(" ") { link(it) })
        assertEquals(listOf(7_000_000, 7_000_000, PNG.size), large.pictures.map { it.bytes.size })
        assertTrue("- ${link(3)}: 한 번에 모두 20MB까지만 넘긴다" in large.describeAfter(""))

        gitHub.onDownload = { clock.now += Duration.ofMinutes(3) }
        assertEquals(1, collect("${link(4)} ${link(5)}").pictures.size)
    }

    private fun collect(prompt: String): AttachedPictures = collector.collect(RepositoryRef("octo/sample"), issue = 12, pullRequest = 3, prompt)

    companion object {
        private val PNG: ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0)
        private val JPEG: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        private val WEBP: ByteArray = "RIFF1234WEBPVP8 ".toByteArray()

        private fun id(number: Int): String = "0a000000-0000-4000-8000-${"$number".padStart(12, '0')}"

        private fun link(number: Int): String = "https://github.com/user-attachments/assets/${id(number)}"
    }
}
