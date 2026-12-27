package com.ade.domain

private const val MAX_PATH_WORDS = 5
private const val MAX_COUNTED_BYTES = 2 * 1024 * 1024

// 경로 뒤에 줄이나 줄의 범위가 올 수 있다. 그 뒤의 문장 부호는 설명의 것이다.
private val PLACE = Regex("""(.*?)(?::(\d{1,7})(?:[-,]\d+)*)?[:,]?""", RegexOption.DOT_MATCHES_ALL)
private val SPACES = Regex("""\s+""")

// agent가 근거로 든 "경로 설명"이나 "경로:줄 설명"의 파일. 그 commit에 없는 파일이거나 없는 줄이면 null이다.
// 작업 공간이 아니라 commit에서 찾으므로, agent가 만들어 둔 파일이나 밖을 가리키는 link는 근거가 되지 않는다.
// 경로에 빈칸이 있을 수 있어, 앞에서부터 빈칸마다 끊어 있는 파일을 찾는다.
fun RepositorySnapshots.findEvidence(snapshot: RepositorySnapshot, evidence: String): RepositoryEntry? {
    val words: List<String> = evidence.trim().split(SPACES)
    return (1..minOf(words.size, MAX_PATH_WORDS)).firstNotNullOfOrNull { count ->
        val (path: String, line: String) = checkNotNull(PLACE.matchEntire(words.take(count).joinToString(" ").replace("`", ""))).destructured
        find(snapshot, path)?.takeIf { it.type == EntryType.FILE && (line.isEmpty() || hasLine(snapshot, it, line.toInt())) }
    }
}

private fun RepositorySnapshots.hasLine(snapshot: RepositorySnapshot, file: RepositoryEntry, line: Int): Boolean =
    line > 0 && (file.size > MAX_COUNTED_BYTES || line <= read(snapshot, file.path).removeSuffix("\n").lineSequence().count())
