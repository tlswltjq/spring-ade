package com.ade.preflight

import com.ade.storage.CommandLine
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

// 서버가 직접 쓰는 것: git, 파일 이름의 문자 집합, 요청을 받을 port, 작업 폴더.
class MachineCheck(
    private val settings: Settings,
    private val directory: Path,
    // 테스트가 바꾼다.
    private val fileNameEncoding: String = System.getProperty("sun.jnu.encoding").orEmpty(),
) {
    fun run(): List<Finding> = listOf(git(), encoding()) + listOfNotNull(port()) + workspace() + listOfNotNull(windowsDrive())

    private fun git(): Finding {
        val fix = "git 2.31 이상을 설치합니다. Ubuntu면 sudo apt install git입니다."
        val output: String = try {
            CommandLine("git", Duration.ofSeconds(20)).run(directory, "--version").trim()
        } catch (e: IOException) {
            return fail("git을 실행하지 못했습니다.", fix)
        }
        return if (isSupportedGit(output)) ok(output) else fail("git이 너무 오래됐습니다: $output", fix)
    }

    private fun encoding(): Finding =
        if (fileNameEncoding.equals("UTF-8", ignoreCase = true)) ok("파일 이름의 문자 집합은 UTF-8입니다.")
        else fail("파일 이름의 문자 집합이 UTF-8이 아닙니다: $fileNameEncoding. 한글이 든 파일 이름을 다루지 못합니다.", "export LANG=C.UTF-8을 실행하고 ~/.bashrc에도 적습니다. ./gradlew --stop 뒤에 다시 합니다.")

    // 서버를 켠 채로 점검할 수도 있어(sudo ade check) 쓰고 있어도 실패로 보지 않는다. 쓰는 것이 ADE인지는 알 수 없다.
    private fun port(): Finding? {
        val port: Int = settings.environment.getProperty("server.port", "8080").trim().toIntOrNull()?.takeIf { it in 0..65535 }
            ?: return fail("server.port가 port의 번호가 아닙니다.", "0부터 65535 사이의 수를 적습니다.")
        // 0이면 켤 때마다 비어 있는 것을 고른다.
        if (port == 0) return null
        return try {
            ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port)) }
            ok("요청을 받을 port ${port}이 비어 있습니다.")
        } catch (e: IOException) {
            warn(
                "port ${port}을 이미 다른 것이 쓰고 있거나 쓸 권한이 없습니다.",
                "ADE를 켜 둔 채로 점검했으면 그대로 둡니다. 아니면 서버가 뜨지 않습니다. 그것을 끄거나(ss -ltnp로 찾습니다) ade-local.yml의 server.port에 다른 번호를 적습니다.",
            )
        }
    }

    private fun workspace(): List<Finding> {
        val root: Path = settings.properties.workspace?.root?.toAbsolutePath() ?: return emptyList()
        try {
            Files.delete(Files.createTempFile(Files.createDirectories(root), "preflight", null))
        } catch (e: IOException) {
            return listOf(fail("작업 폴더에 쓸 수 없습니다: $root", "폴더의 권한을 고치거나 ade.workspace.root에 다른 폴더를 적습니다."))
        }
        val freeGb: Long = Files.getFileStore(root).usableSpace / GB
        return listOf(
            if (freeGb >= FREE_GB) ok("작업 폴더 $root (남은 공간 ${freeGb}GB)")
            else warn("작업 폴더 ${root}에 남은 공간이 ${freeGb}GB입니다. 저장소의 clone과 빌드 결과가 들어갑니다.", "${FREE_GB}GB 이상 비우거나 ade.workspace.root에 다른 폴더를 적습니다."),
        )
    }

    // WSL에서 Windows의 drive는 느리고, 파일의 주인과 실행 권한이 Linux와 다르다.
    private fun windowsDrive(): Finding? {
        val inside: List<Path> = listOfNotNull(directory, settings.properties.workspace?.root?.toAbsolutePath()).filter { WINDOWS_DRIVE.containsMatchIn(it.toString()) }
        return if (inside.isEmpty() || !isWsl()) null
        else fail("Windows의 drive에 있는 폴더를 씁니다: ${inside.joinToString()}", "WSL의 홈 폴더(~)에 저장소를 다시 clone하고, ade.workspace.root도 그 안에 둡니다.")
    }

    private fun isWsl(): Boolean = try {
        Files.readString(Path.of("/proc/version")).contains("microsoft", ignoreCase = true)
    } catch (e: IOException) {
        false
    }

    companion object {
        // 서버는 token을 환경 변수 GIT_CONFIG_COUNT로 넘긴다. 2.31보다 오래된 git은 이것을 모른 채 token 없이 연결한다.
        fun isSupportedGit(version: String): Boolean {
            val (major: Int, minor: Int) = Regex("(\\d+)\\.(\\d+)").find(version)?.destructured?.let { (a, b) -> a.toInt() to b.toInt() } ?: return false
            return major > 2 || (major == 2 && minor >= 31)
        }

        private const val GB = 1024L * 1024 * 1024
        private const val FREE_GB = 10
        private val WINDOWS_DRIVE = Regex("^/mnt/[a-z](/|$)")
    }
}
