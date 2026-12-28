package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubAccess
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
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
//   <root>/repos/<owner>/<name>     서버만 쓰는 clone. 처음 쓸 때 받는다.
//   <root>/projects/<프로젝트 id>   프로젝트로 등록한 저장소의 clone. 저장소의 이름이 바뀌어도 그대로 쓴다.
//   <root>/partial                  받는 중인 clone
@Component
@ConditionalOnWorker
class GitClones(
    private val endpoint: GitHubEndpoint,
    private val credentials: GitHubCredentialProvider,
    workspaceRoot: WorkspaceRoot,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()
    private val partialRoot: Path = root.resolve("partial")

    // 저장소마다 하나. 같은 clone의 branch와 worktree를 함께 고치면 git이 서로의 lock에 걸려 실패한다.
    private val locks = ConcurrentHashMap<Path, ReentrantLock>()

    // 이 컴퓨터의 설정보다 앞서는 설정을 넣은 git. GitHub에 연결하는 명령에는 runRemote를 쓴다.
    val git = CommandLine("git", TIME_LIMIT, gitEnvironment(SETTINGS))

    fun path(repository: RepositoryRef): Path = repository.projectId?.let { root.resolve(PROJECTS).resolve(it.value) } ?: root.resolve(REPOS).resolve(repository.name)

    // clone을 고치는 동안 잡는다. commit을 읽기만 할 때는 필요 없다. 서버가 멈추는 중이면 기다리지 않고 InterruptedException을 던진다.
    fun <T> locking(repository: RepositoryRef, action: () -> T): T {
        val lock: ReentrantLock = locks.computeIfAbsent(path(repository)) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            return action()
        } finally {
            lock.unlock()
        }
    }

    // branch의 최신 commit을 받고, 그 commit을 가리키는 ref를 돌려준다. clone이 없으면 먼저 받는다.
    fun fetch(repository: RepositoryRef, branch: String, label: String = "기준 브랜치"): String = fetch(repository, "refs/heads/$branch", "refs/remotes/origin/$branch", "$label($branch)를")

    // PR의 마지막 commit을 받고, 그 commit을 가리키는 ref를 돌려준다. branch의 이름을 몰라도 되고, branch를 지운 뒤에도 GitHub에 남아 있다.
    fun fetchPullRequest(repository: RepositoryRef, number: Int): String = fetch(repository, "refs/pull/$number/head", pullRequestRef(number), "PR #${number}의 커밋을")

    // clone에서 그 PR의 commit을 가리키는 ref.
    fun pullRequestRef(number: Int): String = "refs/ade/pulls/$number"

    private fun fetch(repository: RepositoryRef, source: String, fetched: String, target: String): String = locking(repository) {
        try {
            if (!Files.exists(path(repository))) {
                clone(repository)
            }
            // 지워진 branch의 기록을 먼저 없앤다. release가 남아 있으면 release/1.0을 받지 못한다.
            runRemote(repository, "remote", "prune", "origin")
            runRemote(repository, "fetch", "--no-tags", "origin", "+$source:$fetched")
        } catch (e: IllegalStateException) {
            if (isOutage(e)) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            log.error("저장소를 받지 못했다: repo={}, ref={}", repository.name, source, e)
            throw TaskPreparationException("저장소에서 $target 받지 못했습니다.", cause = e)
        }
        fetched
    }

    // 실패한 까닭이 GitHub에 닿지 않은 것인지. 예: fatal: unable to access '…': The requested URL returned error: 502
    fun isOutage(e: IllegalStateException): Boolean = e.message.orEmpty().let { OUTAGE.containsMatchIn(it) && !REFUSED.containsMatchIn(it) }

    // clone에서 GitHub에 연결하는 명령을 실행한다.
    fun runRemote(repository: RepositoryRef, vararg arguments: String): String = runRemoteIn(path(repository), repository) { url ->
        // 받은 뒤에 저장소의 이름이 바뀌었으면 clone에 적힌 주소가 옛것이다. 그 이름을 다른 저장소가 쓰고 있을 수도 있다.
        val clone: Path = path(repository)
        if (git.run(clone, "config", "--get", "remote.origin.url").trim() != url) git.run(clone, "remote", "set-url", "origin", url)
        arguments.toList()
    }

    // git merge-tree --write-tree를 쓸 수 있는지. 모르는 option을 넣은 git은 129로 끝나 서버를 멈추는 신호와 가릴 수 없다. 먼저 본다.
    fun canMergeTrees(): Boolean {
        val (major: Int, minor: Int) = VERSION.find(git.run(root, "version"))?.destructured?.toList()?.map { it.toInt() } ?: return false
        return major * 100 + minor >= 240
    }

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
        listOf(REPOS, PROJECTS).forEach { Files.walkFileTree(root.resolve(it), visitor) }
        return files
    }

    // 받다가 서버가 꺼지면 반쯤 받은 폴더가 남는다. 다 받은 뒤에 제자리로 옮겨, 있으면 온전한 clone이게 한다.
    private fun clone(repository: RepositoryRef) {
        val target: Path = path(repository)
        // 지난번 서버의 git이 아직 받는 중일 수 있어 폴더를 함께 쓰지 않는다.
        val partial: Path = Files.createTempDirectory(Files.createDirectories(partialRoot), "clone")
        Files.createDirectories(target.parent)
        // 줄바꿈을 바꾸지 않는다. Windows의 git은 CRLF로 바꾸기도 하는데, agent는 Linux container에서 실행된다.
        runRemoteIn(target.parent, repository) { url -> listOf("clone", "--no-checkout", "--config", "core.autocrlf=false", url, partial.toString()) }
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
    }

    // arguments는 저장소의 지금 주소를 받아 명령을 만든다. GitHub가 token을 거절했으면 새 token으로 한 번 더 한다. 거절했으면 push도 아무것도 바꾸지 않았다.
    fun runRemoteIn(directory: Path, repository: RepositoryRef, arguments: (String) -> List<String>): String {
        val access: GitHubAccess = credentials.access(repository)
        return try {
            run(directory, access, arguments)
        } catch (e: IllegalStateException) {
            if (!UNAUTHORIZED.containsMatchIn(e.message.orEmpty()) || !credentials.discard(repository, access.token)) throw e
            run(directory, credentials.access(repository), arguments)
        }
    }

    // 파일을 꺼내는 명령에 쓴다. 이 컴퓨터에 git-lfs를 설치해 두었으면 꺼내면서 GitHub에 연결한다.
    fun loggedInGit(repository: RepositoryRef): CommandLine = loggedInGit(credentials.access(repository))

    private fun run(directory: Path, access: GitHubAccess, arguments: (String) -> List<String>): String =
        loggedInGit(access).run(directory, *arguments(urlOf(access)).toTypedArray())

    private fun urlOf(access: GitHubAccess): String = "${endpoint.gitUrl}/${access.name}.git"

    private fun loggedInGit(access: GitHubAccess): CommandLine {
        val url: String = urlOf(access)
        val login: String = Base64.getEncoder().encodeToString("x-access-token:${access.token}".toByteArray())
        val settings: List<Pair<String, String>> = listOf(
            // GitHub token. 인자나 파일에 적지 않는다.
            "http.${endpoint.gitUrl}/.extraHeader" to "Authorization: Basic $login",
            // 이 컴퓨터의 설정(url.*.insteadOf)이 주소를 SSH로 바꾸면 GitHub token 대신 SSH key를 쓰게 된다.
            // 가장 길게 맞는 것이 이기므로, 저장소의 주소 전체를 자기 자신으로 바꾸게 해 둔다.
            "url.$url.insteadOf" to url,
            "url.$url.pushInsteadOf" to url,
        )
        return CommandLine("git", TIME_LIMIT, gitEnvironment(SETTINGS + settings))
    }

    companion object {
        private const val REPOS = "repos"
        private const val PROJECTS = "projects"
        private val TIME_LIMIT: Duration = Duration.ofMinutes(10)
        private const val LOCK_WAITS = 100
        private const val LOCK_WAIT_MILLIS = 100L

        private val VERSION = Regex("(\\d+)\\.(\\d+)")

        private val OUTAGE = Regex(
            "returned error: (429|5\\d\\d)|HTTP (429|5\\d\\d)|Could not resolve host|Failed to connect|Couldn't connect|Connection (refused|reset|timed out)|" +
                "Operation timed out|connection timeout|Timeout was reached|HTTP/2 stream .* not closed cleanly|Empty reply from server|early EOF|unexpected disconnect|hung up unexpectedly|RPC failed|SSL_ERROR_SYSCALL|unexpected eof|" +
                // Ubuntu의 git은 OpenSSL이 아니라 GnuTLS를 쓴다.
                "TLS connection was non-properly terminated|Error in the (pull|push) function",
            RegexOption.IGNORE_CASE,
        )

        // GitHub가 답은 했다. 거절한 뒤에 연결을 끊어 위의 말도 함께 나온다. 예: 너무 큰 push는 413이다.
        private val REFUSED = Regex("(returned error: |HTTP )4(?!29)\\d\\d")

        // 답이 401이면 git은 이름과 비밀번호를 물으려다 실패한다(GIT_TERMINAL_PROMPT=0).
        private val UNAUTHORIZED = Regex("returned error: 401|Authentication failed|could not read (Username|Password)", RegexOption.IGNORE_CASE)

        // 모든 git에 넣는 설정. 이 컴퓨터의 설정보다 앞선다.
        private val SETTINGS: List<Pair<String, String>> = listOf(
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

        // push가 왜 거절됐는지 문장으로 구분하므로(GitWorkspaceManager) 언어를 영어로 고정한다.
        private fun gitEnvironment(settings: List<Pair<String, String>>): Map<String, String> =
            settings.flatMapIndexed { index, (key, value) -> listOf("GIT_CONFIG_KEY_$index" to key, "GIT_CONFIG_VALUE_$index" to value) }
                .toMap() + ("GIT_CONFIG_COUNT" to "${settings.size}") + ("GIT_ATTR_NOSYSTEM" to "1") + ("LC_ALL" to "C")
    }
}
