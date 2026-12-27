package com.ade.storage

import com.ade.domain.LocalProjectCatalog
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.ade.testRuntime
import com.ade.testAttempt
import com.ade.testContainerSettings
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// agent의 container 안에서 Testcontainers로 MySQL을 띄운다(docker/agent/test-database). 서버가 agent와 검증을 띄우는 것과 같은 제한이다.
@Tag("container")
class TestDatabasesTest(
    @param:TempDir private val temp: Path,
) {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val volume = "ade-test-${UUID.randomUUID()}"
    private val containers = DockerAgentContainers(
        testContainerSettings(volume, memory = "2g"),
        LocalProjectCatalog(emptyList()),
        WorkspaceRoot(temp.resolve("ade")),
    )
    private lateinit var workspace: Workspace

    // 이 테스트의 classpath를 작업 공간에 넣는다. container 안에서 의존성을 받지 않아도 된다.
    @OptIn(ExperimentalPathApi::class)
    @BeforeEach
    fun createWorkspace() {
        workspace = createTestWorkspace(temp, mapOf("file.txt" to ""))
        val libraries: Path = Files.createDirectories(workspace.directory.resolve("lib"))
        val classes: Path = Files.createDirectories(workspace.directory.resolve("classes"))
        System.getProperty("java.class.path").split(":").map { Path.of(it) }.filter { it.exists() }.forEach {
            if (it.isDirectory()) it.copyToRecursively(classes, followLinks = false, overwrite = true) else Files.copy(it, libraries.resolve(it.name))
        }
    }

    @AfterEach
    fun cleanUp() {
        containers.removeAll()
        docker.run(temp, "volume", "rm", "--force", "$volume-caches", "$volume-wrapper", "$volume-downloads")
    }

    @Test
    @DisplayName("Testcontainers로 mysql:8.4를 띄우면 저마다 새 DB다. 다른 image나 따를 수 없는 설정은 이유를 적어 거절한다")
    fun startsMySql() {
        val output: String = run(PROBE)

        val expected = listOf(
            "user=test@%", "row=한글🎮", "zone=2026-01-01 09:00:00", "second=other_db root@% 77 88 1", "collation=utf8mb4_bin utf8mb4_bin", "fresh=0", "logs=true", "default-conf=true", "stopped=true",
        )
        expected.forEach { assertTrue(it in output.lines(), "$it\n$output") }
        assertTrue(output.contains("version=8.4."), output)
        listOf("없는 image: postgres:16", "바꿀 수 없습니다: --lower_case_table_names=1", "실행합니다: /etc/my.cnf").forEach { assertTrue(Regex("rejected=.*$it").containsMatchIn(output), "$it\n$output") }
    }

    @Test
    @DisplayName("테스트의 JVM이 정리하지 못하고 죽으면 MySQL도 끝내고 자료를 지운다")
    fun removesAbandonedDatabase() {
        val output: String = run("$PROBE die\nfor i in $(seq 100); do [ -z \"$(ls -A /tmp/ade-test-databases)\" ] && break; sleep 0.1; done\necho \"left=$(pgrep -fc usr/sbin/[m]ysqld) $(ls -A /tmp/ade-test-databases | wc -l)\"")

        assertTrue("running=true" in output.lines(), output)
        assertTrue("left=0 0" in output.lines(), output)
    }

    @Test
    @DisplayName("명령에 넘긴 인증 정보는 DB를 띄우는 process에 넘어가지 않는다. 명령의 종료 코드와 출력은 그대로다")
    fun hidesCredential() {
        val script = "until curl -sf localhost:2375/_ping > /dev/null; do sleep 0.1; done; pid=$(pgrep -f [T]estDatabases); tr '\\0' '\\n' < /proc/\$pid/environ | cut -d= -f1 | sort | tr '\\n' ' '; exit 7"
        containers.start(testAttempt(), workspace, testRuntime(), listOf("bash", "-c", script), mapOf("SECRET" to "s3cret")).use { container ->
            assertEquals("LANG PATH ", container.process.inputStream.bufferedReader().readText())
            assertEquals(7, container.process.waitFor())
        }
    }

    private fun run(script: String): String =
        containers.start(testAttempt(), workspace, testRuntime(), listOf("bash", "-c", "exec 2>&1\n$script\ncat /tmp/ade-test-databases.log")).use { container ->
            container.process.outputStream.close()
            container.process.inputStream.bufferedReader().readText() + container.process.errorStream.bufferedReader().readText()
        }

    companion object {
        private const val PROBE = "java -cp 'classes:lib/*' com.ade.storage.TestDatabasesProbeKt"
    }
}
