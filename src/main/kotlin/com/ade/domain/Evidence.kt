package com.ade.domain

private const val MAX_PATH_WORDS = 5
private const val MAX_COUNTED_BYTES = 2 * 1024 * 1024

// 경로 뒤에 줄이 올 수 있다. 예: a.kt:12, a.kt:L12, a.kt#L12. 줄에 붙은 것(범위, 문장 부호, "에서")은 설명의 것이다.
private val PLACE = Regex("""(.*?)(?:(?::L?|#L)(\d{1,7})(?!\d).*|[:,]?)""", RegexOption.DOT_MATCHES_ALL)
private val SPACES = Regex("""\s+""")
private val EMPHASIS = Regex("""`|\*\*""")

// agent에게 보이는 작업 공간(DockerAgentContainers)이나 지금 폴더에서 시작한 경로도 저장소의 맨 위에서 시작한 것이다.
private val ROOT = Regex("""^(?:/workspace/|\./)""")

// agent가 근거로 든 "경로 설명"이나 "경로:줄 설명"의 파일. 그 commit에 없는 파일이거나 없는 줄이면 null이다.
// 작업 공간이 아니라 commit에서 찾으므로, agent가 만들어 둔 파일이나 밖을 가리키는 link는 근거가 되지 않는다.
// 경로에 빈칸이 있을 수 있어, 앞에서부터 빈칸마다 끊어 있는 파일을 찾는다.
fun RepositorySnapshots.findEvidence(snapshot: RepositorySnapshot, evidence: String): RepositoryEntry? {
    val words: List<String> = evidence.replace(EMPHASIS, "").trim().replace(ROOT, "").split(SPACES)
    return (1..minOf(words.size, MAX_PATH_WORDS)).firstNotNullOfOrNull { count ->
        val (path: String, line: String) = checkNotNull(PLACE.matchEntire(words.take(count).joinToString(" "))).destructured
        find(snapshot, path)?.takeIf { it.type == EntryType.FILE && (line.isEmpty() || hasLine(snapshot, it, line.toInt())) }
    }
}

private fun RepositorySnapshots.hasLine(snapshot: RepositorySnapshot, file: RepositoryEntry, line: Int): Boolean =
    line > 0 && (file.size > MAX_COUNTED_BYTES || line <= read(snapshot, file.path).removeSuffix("\n").lineSequence().count())
