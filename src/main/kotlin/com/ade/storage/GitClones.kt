package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.TaskPreparationException
import com.ade.domain.WorkspaceRoot
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils

// 저장소마다 clone 하나를 둔다. 작업의 작업 공간과 분석이 함께 쓴다.
//   <root>/repos/<owner>/<name>   서버만 쓰는 clone. 처음 쓸 때 받는다.
//   <root>/partial                받는 중인 clone
@Component
@ConditionalOnWorker
class GitClones(
    private val gitHubConnection: GitHubConnection,
    workspaceRoot: WorkspaceRoot,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()
    private val partialRoot: Path = root.resolve("partial")

    // 저장소마다 하나. 같은 clone의 branch와 worktree를 함께 고치면 git이 서로의 lock에 걸려 실패한다.
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    // 이 컴퓨터의 설정보다 앞서는 설정과 GitHub token을 넣은 git.
    val git = CommandLine("git", Duration.ofMinutes(10), gitEnvironment(gitHubConnection))

    fun path(repo: String): Path = root.resolve("repos").resolve(repo)

    // clone을 고치는 동안 잡는다. commit을 읽기만 할 때는 필요 없다. 서버가 멈추는 중이면 기다리지 않고 InterruptedException을 던진다.
    fun <T> locking(repo: String, action: () -> T): T {
        val lock: ReentrantLock = locks.computeIfAbsent(repo) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            return action()
        } finally {
            lock.unlock()
        }
    }

    // branch의 최신 commit을 받고, 그 commit을 가리키는 ref를 돌려준다. clone이 없으면 먼저 받는다.
    fun fetch(repo: String, branch: String, label: String = "기준 branch"): String = locking(repo) {
        val fetched = "refs/remotes/origin/$branch"
        try {
            if (!Files.exists(path(repo))) {
                clone(repo)
            }
            // 지워진 branch의 기록을 먼저 없앤다. release가 남아 있으면 release/1.0을 받지 못한다.
            runRemote(repo, "remote", "prune", "origin")
            runRemote(repo, "fetch", "--no-tags", "origin", "+refs/heads/$branch:$fetched")
        } catch (e: IllegalStateException) {
            if (isOutage(e)) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            log.error("저장소를 받지 못했다: repo={}, branch={}", repo, branch, e)
            throw TaskPreparationException("저장소에서 $label($branch)를 받지 못했습니다.", cause = e)
        }
        fetched
    }

    // 실패한 까닭이 GitHub에 닿지 않은 것인지. 예: fatal: unable to access '…': The requested URL returned error: 502
    fun isOutage(e: IllegalStateException): Boolean = e.message.orEmpty().let { OUTAGE.containsMatchIn(it) && !REFUSED.containsMatchIn(it) }

    // clone에서 GitHub에 연결하는 명령을 실행한다.
    fun runRemote(repo: String, vararg arguments: String): String = runRemoteIn(path(repo), repo, *arguments)

    // 서버를 시작할 때 부른다. 지난번 서버와 함께 끝나지 않은 git이 남긴 것을 치운다.
    fun cleanUp() {
        try {
            FileSystemUtils.deleteRecursively(partialRoot)
        } catch (e: IOException) {
            // 지난번 서버의 git이 아직 받는 중이다. 새 clone은 다른 폴더에 받으므로 남아도 된다. 다음에 시작할 때 지운다.
            log.warn("받다 만 clone을 지우지 못했다", e)
        }
        // 서버만 강제로 끝나면 git은 하던 일을 마저 하고 lock을 지운다. 잠시 기다려도 남아 있으면 git도 함께 끝난 것이다.
        var waits = 0
        while (lockFiles().isNotEmpty() && waits++ < LOCK_WAITS) Thread.sleep(LOCK_WAIT_MILLIS)
        lockFiles().forEach {
            log.warn("git이 남긴 lock을 지운다: {}", it)
            Files.deleteIfExists(it)
        }
    }

    // clone에는 .git만 있다(--no-checkout). 작업 공간의 index를 잠그는 lock도 그 안에 있다.
    private fun lockFiles(): List<Path> {
        val files: MutableList<Path> = mutableListOf()
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                // locked는 worktree를 만드는 동안 git이 두는 파일이다.
                if (file.fileName.toString().endsWith(".lock") || (file.endsWith("locked") && file.parent.parent.endsWith(".git/worktrees"))) files.add(file)
                return FileVisitResult.CONTINUE
            }

            // 보는 사이에 git이 지웠다.
            override fun visitFileFailed(file: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(directory: Path, e: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        }
        Files.walkFileTree(root.resolve("repos"), visitor)
        return files
    }

    // 받다가 서버가 꺼지면 반쯤 받은 폴더가 남는다. 다 받은 뒤에 제자리로 옮겨, 있으면 온전한 clone이게 한다.
    private fun clone(repo: String) {
        val target: Path = path(repo)
        // 지난번 서버의 git이 아직 받는 중일 수 있어 폴더를 함께 쓰지 않는다.
        val partial: Path = Files.createTempDirectory(Files.createDirectories(partialRoot), "clone")
        Files.createDirectories(target.parent)
        // 줄바꿈을 바꾸지 않는다. Windows의 git은 CRLF로 바꾸기도 하는데, agent는 Linux container에서 실행된다.
        runRemoteIn(target.parent, repo, "clone", "--no-checkout", "--config", "core.autocrlf=false", url(repo), partial.toString())
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
    }

    // 이 컴퓨터의 설정(url.*.insteadOf)이 주소를 SSH로 바꾸면 GitHub token 대신 SSH key를 쓰게 된다.
    // 가장 길게 맞는 것이 이기므로, 저장소의 주소 전체를 자기 자신으로 바꾸게 해 둔다.
    fun runRemoteIn(directory: Path, repo: String, vararg arguments: String): String =
        git.run(directory, "-c", "url.${url(repo)}.insteadOf=${url(repo)}", "-c", "url.${url(repo)}.pushInsteadOf=${url(repo)}", *arguments)

    fun url(repo: String): String = "${gitHubConnection.gitUrl}/$repo.git"

    companion object {
        private const val LOCK_WAITS = 100
        private const val LOCK_WAIT_MILLIS = 100L

        private val OUTAGE = Regex(
            "returned error: (429|5\\d\\d)|HTTP (429|5\\d\\d)|Could not resolve host|Failed to connect|Couldn't connect|Connection (refused|reset|timed out)|" +
                "Operation timed out|connection timeout|Timeout was reached|HTTP/2 stream .* not closed cleanly|Empty reply from server|early EOF|unexpected disconnect|hung up unexpectedly|RPC failed|SSL_ERROR_SYSCALL|unexpected eof|" +
                // Ubuntu의 git은 OpenSSL이 아니라 GnuTLS를 쓴다.
                "TLS connection was non-properly terminated|Error in the (pull|push) function",
            RegexOption.IGNORE_CASE,
        )

        // GitHub가 답은 했다. 거절한 뒤에 연결을 끊어 위의 말도 함께 나온다. 예: 너무 큰 push는 413이다.
        private val REFUSED = Regex("(returned error: |HTTP )4(?!29)\\d\\d")

        // 모든 git에 넣는 설정. 이 컴퓨터의 설정보다 앞선다. push가 왜 거절됐는지 문장으로 구분하므로(GitWorkspaceManager) 언어를 영어로 고정한다.
        private fun gitEnvironment(connection: GitHubConnection): Map<String, String> {
            val login: String = Base64.getEncoder().encodeToString("x-access-token:${connection.token}".toByteArray())
            val settings: List<Pair<String, String>> = listOf(
                // GitHub token. 인자나 파일에 적지 않는다.
                "http.${connection.gitUrl}/.extraHeader" to "Authorization: Basic $login",
                // 이 컴퓨터에 저장된 다른 로그인으로 대신하지 않는다.
                "credential.helper" to "",
                // hook을 실행하지 않는다. 경로가 상대 경로면 agent가 만든 파일이 서버에서 실행된다.
                "core.hooksPath" to "/dev/null",
                "core.fsmonitor" to "false",
                // 이 컴퓨터에서만 무시하거나 바꿔 넣게 해 둔 파일을 따르지 않는다. agent가 만든 파일이 PR에서 빠지거나 다르게 들어간다.
                "core.excludesFile" to "/dev/null",
                "core.attributesFile" to "/dev/null",
                "init.templateDir" to "",
            )
            return settings.flatMapIndexed { index, (key, value) -> listOf("GIT_CONFIG_KEY_$index" to key, "GIT_CONFIG_VALUE_$index" to value) }
                .toMap() + ("GIT_CONFIG_COUNT" to "${settings.size}") + ("GIT_ATTR_NOSYSTEM" to "1") + ("LC_ALL" to "C")
        }
    }
}
