package com.ade.domain

import java.time.Duration

// agent가 고친 것을 서버가 확인하는 명령. 저장소의 설정(ade.repositories)에서 만든다.
class Check(
    // 저장소 안의 폴더. 이 가운데 파일이 바뀐 폴더에서 실행한다. "."은 저장소 전체다.
    val paths: List<String>,
    // 그 폴더 안에서 실행하는 shell 명령. exit code가 0이면 통과다.
    val command: String,
    // 한 번 실행하는 시간의 상한.
    val timeLimit: Duration,
    // 저장소 안의 폴더나 파일. 이 가운데 하나라도 바뀌면 paths가 그대로여도 모두 실행한다. 예: 함께 쓰는 library
    val dependsOn: List<String> = emptyList(),
) {
    init {
        require(paths.isNotEmpty()) { "ade.repositories의 checks에 paths가 없습니다." }
        require(paths.all { it == ROOT || PATH.matches(it) }) { "checks의 paths는 저장소 안의 폴더여야 합니다(예: auth, services/order): $paths" }
        // 글자 그대로 비교한다. 받으면 아무것도 맞지 않아, 검증이 빠진 것을 아무도 모른다.
        (paths + dependsOn).firstOrNull { '*' in it }?.let { throw IllegalArgumentException("checks의 paths와 depends-on에는 *를 쓸 수 없습니다. 폴더를 하나씩 적습니다: $it") }
        // 저장소 전체에 기대는 것은 paths에 "."을 적는 것과 같아 받지 않는다.
        require(dependsOn.all { PATH.matches(it) }) { "checks의 depends-on은 저장소 안의 폴더나 파일이어야 합니다(예: libs/common, gradle/libs.versions.toml): $dependsOn" }
        require(command.isNotBlank()) { "ade.repositories의 checks에 run이 비어 있습니다." }
        require(timeLimit.isPositive) { "checks의 time-limit은 0보다 커야 합니다." }
    }

    // changedFiles에 맞는 실행. 폴더마다 하나다. affectedDirectories는 그대로지만 기대는 것이 바뀐 폴더다. 거기에 기대면 여기서도 실행한다.
    fun runsFor(changedFiles: List<String>, affectedDirectories: Set<String>): List<CheckRun> {
        val dependencyChanged: Boolean = isDependencyChanged(changedFiles, affectedDirectories)
        return paths
            .filter { path -> path == ROOT || dependencyChanged || changedFiles.any { isInside(it, path) } }
            .map { CheckRun(it, command, timeLimit) }
    }

    // 바뀐 것과 상관없이 모두 하는 실행.
    fun allRuns(): List<CheckRun> = paths.map { CheckRun(it, command, timeLimit) }

    // 영향받은 폴더는 기대는 것을 품은 위의 폴더여도 된다. 그 안의 어디까지 영향받는지는 모른다.
    fun isDependencyChanged(changedFiles: List<String>, affectedDirectories: Set<String>): Boolean = dependsOn.any { dependency ->
        changedFiles.any { it == dependency || isInside(it, dependency) } ||
            affectedDirectories.any { it == dependency || isInside(it, dependency) || isInside(dependency, it) }
    }

    private fun isInside(path: String, directory: String): Boolean = path.startsWith("$directory/")

    companion object {
        const val ROOT = "."

        // "/"로 시작하거나 끝나지 않고, "."이나 ".."인 마디가 없다.
        private val PATH = Regex("""(?!\.{1,2}(/|$))[^/]+(/(?!\.{1,2}(/|$))[^/]+)*""")
    }
}

// 폴더 하나에서 명령을 한 번 실행하는 것.
class CheckRun(
    val directory: String,
    val command: String,
    val timeLimit: Duration,
)

// 통과한 검증.
class PassedCheck(
    val directory: String,
    val command: String,
)

class CheckResult(
    val passed: Boolean,
    // 통과하지 못한 이유. 예: exit 1
    val reason: String? = null,
    // 출력의 끝부분.
    val output: String = "",
    // 실제로 쓴 image. 이름과 id다. 예: ade-agent@sha256:...
    val image: String? = null,
)

// 명령을 실행한다. 구현은 storage에 둔다. agent와 같은 제한으로 새 container를 띄우고, 인증 정보는 넣지 않는다.
interface CheckRunner {
    // owner는 이 검증을 맡은 시도나 확인이다. agent가 그 폴더의 파일을 모두 지웠으면 실행하지 않고 null이다. cancel이 오면 멈추고 통과하지 못한 것으로 돌려준다.
    fun run(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, check: CheckRun, cancel: CancelSignal): CheckResult?
}
