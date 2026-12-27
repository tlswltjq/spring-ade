package com.ade.domain

// 저장소의 한 commit.
class RepositorySnapshot(val repository: RepositoryRef, val commit: String)

// 저장소의 commit을 읽는다. 파일을 꺼내지 않고, 작업이 같은 저장소를 받는 중에도 기다리지 않는다. 구현은 storage에 둔다.
// 경로는 저장소의 맨 위에서 시작하고 "/"로 나눈다. 폴더의 ""는 맨 위다. symbolic link는 따라가지 않는다.
interface RepositorySnapshots {
    // 기준 branch의 최신 commit을 받는다. 받지 못하면 TaskPreparationException이다.
    fun take(repository: TargetRepository): RepositorySnapshot

    // 그 경로에 있는 것. 없거나 쓸 수 없는 경로(pathProblem)면 null이다.
    fun find(snapshot: RepositorySnapshot, path: String): RepositoryEntry?

    // 보통의 파일인지. symbolic link, 폴더, submodule이면 false다.
    fun isFile(snapshot: RepositorySnapshot, path: String): Boolean = find(snapshot, path)?.type == EntryType.FILE

    // 폴더 안에 있는 것. recursive면 하위 폴더의 파일까지 담고 폴더는 담지 않는다.
    fun list(snapshot: RepositorySnapshot, directory: String, recursive: Boolean): Limited<RepositoryEntry>

    // 파일의 내용. UTF-8이 아닌 byte는 다른 글자로 바꾼다. 크기는 부르는 쪽이 먼저 확인한다.
    fun read(snapshot: RepositorySnapshot, path: String): String

    // 폴더 안에서 text가 그대로 든 줄을 찾는다. 대소문자를 구분하고, binary 파일은 건너뛴다. 오래 걸리면 SearchTimeoutException이다.
    fun search(snapshot: RepositorySnapshot, directory: String, text: String, limit: Int): Limited<LineMatch>
}

class SearchTimeoutException(cause: Throwable) : RuntimeException(cause)

class RepositoryEntry(
    val path: String,
    val type: EntryType,
    // 파일의 byte 수. 파일이 아니면 0이다.
    val size: Long,
)

enum class EntryType { FILE, DIRECTORY, SYMBOLIC_LINK, SUBMODULE }

class LineMatch(val path: String, val line: Int, val text: String)

// 상한까지만 담은 목록. cut이면 더 있다.
class Limited<T>(val items: List<T>, val cut: Boolean)

// 저장소의 경로로 쓸 수 없는 이유. 쓸 수 있으면 null이다.
fun pathProblem(path: String): String? {
    val segments: List<String> = path.split('/')
    return when {
        path.isEmpty() -> "경로가 비어 있다."
        path.length > MAX_PATH_LENGTH -> "경로가 너무 길다."
        path.any { it.isISOControl() } -> "경로에 제어 문자를 쓸 수 없다."
        !isWellFormed(path) -> "경로에 깨진 글자가 있다."
        '\\' in path -> "경로는 \\가 아니라 /로 나눈다."
        path.startsWith("/") -> "절대 경로는 쓸 수 없다. 저장소의 맨 위에서 시작하는 경로를 쓴다."
        segments.any { it == "." || it == ".." } -> "경로에 .이나 ..을 쓸 수 없다. 저장소의 맨 위에서 시작하는 경로를 쓴다."
        segments.any { it.isEmpty() } -> "경로에 빈 이름이 있다."
        else -> null
    }
}

// 짝이 없는 surrogate가 있으면 false다. JSON에는 넣을 수 있지만 UTF-8로는 쓸 수 없다.
fun isWellFormed(text: String): Boolean = Charsets.UTF_8.newEncoder().canEncode(text)

private const val MAX_PATH_LENGTH = 1000
