package com.ade.storage

import com.ade.domain.CommitAuthor
import com.ade.domain.CommitAuthors
import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.RepositoryRef
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.UnlinkedCommitAuthors
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText

val SAMPLE = RepositoryRef("octo/sample")

// REST API만 쓰는 테스트의 GitHub.
fun testGitHubApi(url: String, token: String = "token"): GitHubApi = GitHubApi(GitHubEndpoint(url, gitUrl = ""), FixedCredentialProvider(token))

// GitHub App이 없는 서버의 커밋 작성자.
val UNLINKED_AUTHORS: CommitAuthors = UnlinkedCommitAuthors()

// GitHub App의 봇 계정.
val BOT = CommitAuthor("ade[bot]", "7+ade[bot]@users.noreply.github.com")

// 봇 계정으로 커밋하는 서버. author를 바꾸면 그것으로 커밋한다.
class BotAuthors(var author: CommitAuthor = BOT) : CommitAuthors {
    override fun find(repository: RepositoryRef): CommitAuthor = author

    override fun isOurs(email: String?): Boolean = email == BOT.email || email == CommitAuthor.UNLINKED.email
}

// git만 쓰는 테스트의 clone.
fun testClones(gitUrl: String, root: WorkspaceRoot, token: String = "unused"): GitClones = GitClones(GitHubEndpoint(apiUrl = "", gitUrl), FixedCredentialProvider(token), root)

// 파일 몇 개가 든 저장소를 만들고 그 작업 공간을 준비한다. 서버의 폴더는 <temp>/ade다.
fun createTestWorkspace(temp: Path, files: Map<String, String>): Workspace {
    val git = CommandLine("git", Duration.ofMinutes(1))
    val origin: Path = Files.createDirectories(temp.resolve("remote/octo/sample.git"))
    files.forEach { (name, content) ->
        val file: Path = origin.resolve(name)
        Files.createDirectories(file.parent)
        file.writeText(content)
    }
    listOf(
        listOf("init", "--quiet", "--initial-branch=main"), listOf("add", "."),
        listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "first"),
    ).forEach { git.run(origin, *it.toTypedArray()) }
    val root = WorkspaceRoot(temp.resolve("ade"))
    return GitWorkspaceManager(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), root), ResourceCredentials(emptyMap()), UNLINKED_AUTHORS, root).prepare(
        Task(TaskId("tsk_1"), "octo/sample", 1, null, null, "agent", "main", TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH),
    )
}
