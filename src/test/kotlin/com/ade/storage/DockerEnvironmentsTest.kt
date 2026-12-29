package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.BuiltInSetups
import com.ade.domain.CancelSignal
import com.ade.domain.CheckRun
import com.ade.domain.ResourceCredentials
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.TargetRepository
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.ade.testAttempt
import com.ade.testContainerSettings
import com.ade.testRuntime
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 저장소에 적은 것을 실제로 설치하고 proxy를 띄운다. 만든 것은 테스트마다 지운다.
@Tag("container")
class DockerEnvironmentsTest(
    @param:TempDir private val temp: Path,
) {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val volumes: String = "ade-test-${UUID.randomUUID()}"
    private val workspace: Workspace = createTestWorkspace(temp, mapOf("file.txt" to "before\n"))
    private val containers: DockerAgentContainers = containers()

    @AfterEach
    fun cleanUp() {
        containers.removeAll()
        containers.removeUnused()
        list("volume", "ls", "--quiet", "--filter", "name=$volumes").forEach { docker.run(temp, "volume", "rm", "--force", it) }
    }

    @Test
    @DisplayName("한 줄로 Node를 설치하고, 적은 주소에서만 라이브러리를 받는다. 받은 것은 다음 작업이 다시 쓰고, 검증은 따로 받는다")
    fun runsNode() {
        val runtime = AgentRuntime("ade-agent", "mise use --global node@24\nnpm install --global yarn@1.22.19", setOf("registry.npmjs.org"))
        workspace.directory.resolve("package.json").writeText("""{"name":"a","version":"1.0.0","packageManager":"pnpm@10.20.0","dependencies":{"is-number":"7.0.0"}}""")

        assertEquals(
            "200 200 403 403 403 \nno-other-proxy\nno-route\n",
            run(
                runtime,
                listOf("api.anthropic.com", "registry.npmjs.org", "repo.maven.apache.org", "github.com", "nodejs.org").joinToString("") { "curl -s -o /dev/null -m 20 -w '%{http_connect} ' https://$it || true; " } +
                    "echo; getent hosts ade-proxy || echo no-other-proxy; curl -s -m 5 --noproxy '*' https://1.1.1.1 || echo no-route",
            ),
        )
        assertEquals("loaded true\nexit=0\n", run(runtime, "npm install --no-package-lock > /dev/null && node -e 'console.log(\"loaded\", require(\"is-number\")(1))'; echo exit=$?"))
        // 설치하면서 compile하는 라이브러리. header를 nodejs.org에서 받지 않는다.
        val compiled: String = run(runtime, "cd \$(mktemp -d) && npm install --build-from-source bufferutil@4.0.9 && ls node_modules/bufferutil/build/Release/*.node; echo exit=$?")
        assertTrue(compiled.endsWith("/bufferutil.node\nexit=0\n"), compiled)
        assertTrue(run(runtime, "rm -rf node_modules && pnpm install && ls node_modules; echo exit=$?").endsWith("is-number\nexit=0\n"))
        // 설치 명령이 고른 버전은 바뀌지 않는다.
        assertEquals("1.22.19\n", run(runtime, "cd / && yarn --version"))
        // 작업 공간에는 저장소가 부탁하지 않은 것이 남지 않는다.
        assertFalse(workspace.directory.resolve(".pnpm-store").exists())
        assertTrue(run(runtime, "ls ~/.downloads").lines().contains("npm"))
        val check = ContainerCheckRunner(containers, ResourceCredentials(emptyMap())).run(testAttempt(), workspace, runtime, CheckRun(".", "node --version; ls ~/.downloads", Duration.ofMinutes(1)), CancelSignal())
        assertEquals(1, checkNotNull(check).output.lines().count { it.isNotBlank() }, check.output)
        assertEquals("reached\n".repeat(3), run(runtime, "node -e '$SERVER'"))
    }

    @Test
    @DisplayName("한 줄로 Python을 설치하고, pip과 uv로 라이브러리를 받는다")
    fun runsPython() {
        val runtime = AgentRuntime("ade-agent", "mise use --global python@3.14 uv", setOf("pypi.org", "files.pythonhosted.org"))

        val pip: String = run(runtime, "python --version; pip install iniconfig==2.3.0 && python -c 'import iniconfig, ssl, sqlite3; print(\"loaded\")'; echo exit=$?")
        assertTrue(pip.startsWith("Python 3.14.") && pip.endsWith("loaded\nexit=0\n"), pip)
        val uv: String = run(runtime, "uv venv && uv pip install iniconfig==2.3.0 && ls .venv/lib/*/site-packages; echo exit=$?")
        assertTrue("\niniconfig\n" in uv && uv.endsWith("exit=0\n"), uv)
    }

    @Test
    @DisplayName("한 줄로 Go를 설치하고, 적은 주소에서만 라이브러리를 받는다")
    fun runsGo() {
        val runtime = AgentRuntime("ade-agent", "mise use --global go@1.25", setOf("proxy.golang.org", "sum.golang.org"))
        workspace.directory.resolve("go.mod").writeText("module example.com/calc\n\ngo 1.25\n")
        workspace.directory.resolve("calc_test.go").writeText(
            "package calc\n\nimport (\n\t\"testing\"\n\n\t\"github.com/google/go-cmp/cmp\"\n)\n\nfunc TestSum(t *testing.T) {\n\tif d := cmp.Diff(3, 1+2); d != \"\" {\n\t\tt.Fatal(d)\n\t}\n}\n",
        )

        val output: String = run(runtime, "go version; go get github.com/google/go-cmp@v0.7.0 && go test ./...; echo exit=$?")
        assertTrue(output.startsWith("go version go1.25.") && Regex("\nok +\texample.com/calc\t.*\nexit=0\n$").containsMatchIn(output), output)
    }

    @Test
    @DisplayName("들어 있는 환경으로 다른 버전의 Java와 Maven을 설치한다. archive.apache.org에 연결하지 못해도 설치한다. Maven은 proxy를 거쳐 받고, 받은 것만 다음 작업에 남긴다. 테스트용 DB를 띄우는 것은 그대로 돈다")
    fun runsOtherJava() {
        // archive.apache.org는 자주 느려지거나 연결이 끊겨, 거기서 받는 설치 명령은 CI에서 되풀이해 실패했다(#388). 아예 연결하지 못하게 해 두고 설치한다.
        val blocked = AgentRuntime("ade-agent", "printf '%s archive.apache.org\\n' 127.0.0.1 ::1 >> /etc/hosts")
        val runtime: AgentRuntime = BuiltInSetups.join(listOf(blocked) + listOf("java-17", "maven-3.9").map { checkNotNull(BuiltInSetups.on("ade-agent")[it]) })
        val version = "mvn -B -q org.apache.maven.plugins:maven-help-plugin:3.5.1:evaluate -Dexpression=java.version -DforceStdout"

        val output: String = run(runtime, version)
        assertTrue(output.startsWith("17."), output)
        assertEquals("maven-help-plugin\nOK", run(runtime, "ls ~/.downloads/maven/repository/org/apache/maven/plugins | grep help; curl -s --retry 20 --retry-connrefused --retry-delay 1 localhost:2375/_ping"))
    }

    @Test
    @DisplayName("들어 있는 Maven 환경은 받은 파일이 게시된 SHA-512 값과 다르면 설치하지 않는다")
    fun checksMaven() {
        // root로 설치하는 실행 파일이다. mise가 checksum_url을 읽지 않게 되면 여기서 드러난다. 다른 버전의 값과 견주게 해 본다.
        val maven: String = checkNotNull(BuiltInSetups.on("ade-agent")["maven-3.9"]?.setup)
        val mismatched: String = maven.substringBefore("checksum_url=") + "checksum_url=" + maven.substringAfter("checksum_url=").replace("{{ version }}", "3.9.10")
        assertNotEquals(maven, mismatched)

        val failure: SetupFailedException = assertThrows(SetupFailedException::class.java) { containers.prepare(AgentRuntime("ade-agent", mismatched), CancelSignal()) }
        assertTrue("Checksum mismatch" in checkNotNull(failure.message), failure.message)
    }

    @Test
    @DisplayName("Gradle이 toolchain을 찾는 자리에 Java 25를 두고, 명령은 그대로 JDK 21로 돈다")
    fun addsToolchain() {
        val output: String = run(checkNotNull(BuiltInSetups.on("ade-agent")["gradle-java-25"]), "java -version 2>&1; /usr/lib/jvm/25/bin/java -version 2>&1")
        assertEquals(listOf("21", "25"), Regex("version \"(\\d+)").findAll(output).map { it.groupValues[1] }.toList(), output)
    }

    @Test
    @DisplayName("한 번만 설치한다. agent가 설치한 것을 바꿔도 다음 container에는 남지 않는다. 설정에서 빠지면 지운다")
    fun installsOnce() {
        val runtime = AgentRuntime("ade-agent", "echo \$RANDOM > /opt/installed\nchmod 666 /opt/installed", setOf("registry.npmjs.org"))

        // 함께 시작한 작업들이 같은 것을 쓴다. 연결할 주소가 달라도 설치한 것은 하나다.
        val images: List<String?> = Executors.newFixedThreadPool(3).use { workers ->
            listOf(runtime, runtime, runtime.copy(allowedHosts = null)).map { workers.submit<String?> { containers.findPlace(it)?.imageId } }.map { it.get() }
        }
        assertEquals(1, images.distinct().size, images.toString())
        val first: String = run(runtime, "cat /opt/installed; echo changed > /opt/installed; java -version 2>&1 | head -1 | cut -d. -f1")
        assertTrue(first.endsWith("openjdk version \"21\n"), first)
        assertEquals(first.lines().first(), run(runtime, "cat /opt/installed").trim())
        assertEquals("", list("ps", "--all", "--quiet", "--filter", "name=ade-setup-").joinToString())

        // 멈춘 proxy는 다시 띄운다.
        val proxy: String = checkNotNull(containers.findPlace(runtime)).proxyHost
        docker.run(temp, "stop", "--time", "1", proxy)
        assertEquals("200", run(runtime, "curl -s -o /dev/null -m 20 -w '%{http_connect}' https://registry.npmjs.org"))

        fun made(): List<Int> = listOf(
            list("image", "ls", "--quiet", "--filter", "reference=ade-setup", "--filter", "label=ade.server=${serverId()}"),
            list("ps", "--quiet", "--filter", "name=^$proxy$"),
            list("network", "ls", "--quiet", "--filter", "label=ade.proxy=${serverId()}"),
        ).map { it.size }
        containers(runtime).removeUnused()
        assertEquals(listOf(1, 1, 1), made())
        // 한 컴퓨터의 다른 서버는 같은 것을 적어도 따로 만들고, 자기 것만 지운다.
        val other: DockerAgentContainers = containers(testRuntime(), root = "other")
        assertNotEquals(proxy, checkNotNull(other.findPlace(runtime)).proxyHost)
        other.removeUnused()
        assertEquals(listOf(1, 1, 1), made())
        containers(testRuntime()).removeUnused()
        assertEquals(listOf(0, 0, 0), made())
    }

    @Test
    @DisplayName("지우는 사이에 새로 쓰려는 일이 생긴 환경은 지우지 않는다")
    fun keepsNewlyUsed() {
        val settings = testContainerSettings(volumes)
        val environments = DockerEnvironments(settings, docker, temp, serverId = volumes)
        val runtimes: Set<AgentRuntime> = setOf("one", "two").map { AgentRuntime("ade-agent", "echo $it > /opt/installed") }.toSet()
        runtimes.forEach { environments.prepare(it, CancelSignal()) }
        fun made(): Int = list("image", "ls", "--quiet", "--filter", "reference=ade-setup", "--filter", "label=ade.server=$volumes").size
        assertEquals(2, made())

        // 하나를 지울 때마다 다시 묻는다. 첫 번째를 지운 뒤에 둘 다 쓰게 된다.
        val answers: ArrayDeque<Set<AgentRuntime>> = ArrayDeque(listOf(emptySet()))
        environments.removeUnused { answers.removeFirstOrNull() ?: runtimes }
        assertEquals(1, made())
        environments.removeUnused { emptySet() }
        assertEquals(0, made())
    }

    @Test
    @DisplayName("설치하지 못하면 이유를 알리고, 취소하면 멈춘다. container를 남기지 않는다")
    fun reportsFailedSetup() {
        val failure: SetupFailedException = assertThrows(SetupFailedException::class.java) { containers.prepare(AgentRuntime("ade-agent", "id -u; echo broken >&2; exit 3; true"), CancelSignal()) }
        assertTrue(checkNotNull(failure.message).endsWith("exit 3\n0\nbroken"), failure.message)
        // 이슈에 보이는 이유에는 출력이 없다.
        assertFalse("broken" in failure.reason)
        // 첫 줄이 실패하면 뒤를 하지 않는다.
        assertThrows(SetupFailedException::class.java) { containers.prepare(AgentRuntime("ade-agent", "false | true\necho later"), CancelSignal()) }

        val cancel = CancelSignal()
        CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS).execute { cancel.send() }
        assertNull(containers.findPlace(AgentRuntime("ade-agent", "sleep 600"), cancel))
        assertEquals(emptyList<String>(), list("ps", "--all", "--quiet", "--filter", "label=ade.server=${serverId()}"))
        assertNotNull(containers.findPlace(testRuntime()))
    }

    private fun run(runtime: AgentRuntime, script: String): String = containers.start(testAttempt(), workspace, runtime, listOf("bash", "-c", "exec 2>&1; $script")).use { container ->
        container.process.outputStream.close()
        val output: String = container.process.inputStream.bufferedReader().readText()
        container.process.waitFor()
        output + container.process.errorStream.bufferedReader().readText()
    }

    private fun list(vararg arguments: String): List<String> = docker.run(temp, *arguments).lines().filter { it.isNotBlank() }

    private fun serverId(): String = temp.resolve("ade/server-id").toFile().readText()

    private fun containers(vararg runtimes: AgentRuntime, root: String = "ade") = DockerAgentContainers(
        testContainerSettings(volumes),
        LocalProjectCatalog(runtimes.mapIndexed { index, runtime -> TargetRepository("octo/sample$index", "main", runtime, checks = emptyList()) }),
        WorkspaceRoot(temp.resolve(root)),
    )

    companion object {
        // 저장소의 테스트가 container 안에 띄운 서버를 부르는 것.
        private const val SERVER = """require("http").createServer((_, r) => r.end("reached")).listen(8099, "0.0.0.0", async () => { for (const h of ["localhost", "127.0.0.1", "0.0.0.0"]) console.log(await (await fetch("http://" + h + ":8099")).text()); process.exit() })"""
    }
}
