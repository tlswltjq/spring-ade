package com.ade.storage

import com.ade.domain.GitHubConnection
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText

// clone을 따로 쓰는 작업 공간 관리자.
fun GitWorkspaceManager(gitHub: GitHubConnection, credentials: ResourceCredentials, root: WorkspaceRoot): GitWorkspaceManager =
    GitWorkspaceManager(GitClones(gitHub, root), credentials, root)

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
    val gitHub = GitHubConnection(apiUrl = "", gitUrl = temp.resolve("remote").toUri().toString().trimEnd('/'), token = "unused")
    return GitWorkspaceManager(gitHub, ResourceCredentials(emptyMap()), WorkspaceRoot(temp.resolve("ade"))).prepare(
        Task(TaskId("tsk_1"), "octo/sample", 1, null, null, "agent", "main", TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH),
    )
}
