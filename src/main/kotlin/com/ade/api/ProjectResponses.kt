package com.ade.api

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectVerification
import com.ade.domain.SettingsSuggestion
import java.time.Instant

// 아직 정해지지 않은 값은 null이다.
class ProjectResponse(
    val id: String,
    val repository: String,
    val githubRepoId: Long,
    val installationId: Long,
    val defaultBranch: String,
    val isPrivate: Boolean,
    val state: String,
    // BLOCKED일 때의 이유.
    val blockedReason: String?,
    // 바꾸는 요청의 expectedVersion에 적는다.
    val version: Int,
    // 이때부터 쓴 댓글에만 움직인다. GitHub의 시각이다.
    val watchFrom: Instant?,
    // 새 일이 따르는 설정.
    val activeRevision: RevisionResponse?,
    // 마지막으로 저장한 설정과, 그것을 마지막으로 확인한 것.
    val latestRevision: RevisionResponse?,
    val latestVerification: VerificationResponse?,
    // 설정에서 고를 수 있는 것.
    val options: OptionsResponse,
    val createdAt: Instant,
) {
    companion object {
        fun from(setup: ProjectSetup): ProjectResponse = with(setup.project) {
            ProjectResponse(
                id = id.value,
                repository = repository.name,
                githubRepoId = repository.id,
                installationId = repository.installationId,
                defaultBranch = repository.defaultBranch,
                isPrivate = repository.isPrivate,
                state = state.name,
                blockedReason = blockedReason,
                version = version,
                watchFrom = watchFrom,
                activeRevision = setup.active?.let { RevisionResponse.from(it) },
                latestRevision = setup.latest?.let { RevisionResponse.from(it) },
                latestVerification = setup.verification?.let { VerificationResponse.from(it) },
                options = OptionsResponse(setup.profiles.mapValues { (_, runtime) -> RuntimeResponse.from(runtime) }, RuntimeResponse.from(setup.defaultRuntime), setup.taskAgents, setup.analysisAgents),
                createdAt = createdAt,
            )
        }
    }
}

class OptionsResponse(
    val setupProfiles: Map<String, RuntimeResponse>,
    // setupProfile을 적지 않았을 때의 환경.
    val defaultRuntime: RuntimeResponse,
    val agents: List<String>,
    val analysts: List<String>,
)

class RevisionResponse(
    val revisionId: String,
    // 프로젝트마다 1부터 센다.
    val number: Int,
    val settings: SettingsResponse,
    // 저장할 때의 실행 환경. 서버의 설정을 고쳐도 그대로다.
    val runtime: RuntimeResponse,
    val createdAt: Instant,
) {
    companion object {
        fun from(revision: ProjectRevision) =
            RevisionResponse(revision.id.value, revision.number, SettingsResponse.from(revision.settings), RuntimeResponse.from(revision.runtime), revision.createdAt)
    }
}

class SettingsResponse(
    val baseBranch: String,
    val agent: String?,
    val analyst: String?,
    val setupProfile: String?,
    val checks: List<CheckSettingResponse>,
) {
    companion object {
        fun from(settings: ProjectSettings) =
            SettingsResponse(settings.baseBranch, settings.agent, settings.analyst, settings.setupProfile, settings.checks.map { CheckSettingResponse.from(it) })
    }
}

class CheckSettingResponse(
    val paths: List<String>,
    val command: String,
    val timeLimitSeconds: Long,
    val dependsOn: List<String>,
) {
    companion object {
        fun from(check: Check) = CheckSettingResponse(check.paths, check.command, check.timeLimit.toSeconds(), check.dependsOn)
    }
}

class RuntimeResponse(
    val image: String,
    // image에 더 설치하는 명령.
    val setup: String?,
    // 연결할 수 있는 주소. null이면 서버의 기본 목록(docker/proxy/allowed-hosts.txt)이다.
    val allowedHosts: List<String>?,
) {
    companion object {
        fun from(runtime: AgentRuntime) = RuntimeResponse(runtime.image, runtime.setup, runtime.allowedHosts?.sorted())
    }
}

class SuggestionResponse(
    val settings: SettingsResponse,
    // 왜 그렇게 제안했는지와 사람이 확인할 것.
    val notes: List<String>,
) {
    companion object {
        fun from(suggestion: SettingsSuggestion) = SuggestionResponse(SettingsResponse.from(suggestion.settings), suggestion.notes)
    }
}

class VerificationResponse(
    val verificationId: String,
    val revisionId: String,
    // QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELED, INTERRUPTED
    val status: String,
    // 통과하면 바로 그 설정으로 일을 맡기 시작하는지.
    val activate: Boolean,
    // 확인한 commit과 image.
    val baseCommit: String?,
    val imageDigest: String?,
    // 통과하지 못한 이유와 출력의 끝.
    val reason: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val endedAt: Instant?,
    // 지금 실행하는 검증. 실행 중이 아니면 null이다.
    val check: CheckProgressResponse?,
) {
    companion object {
        fun from(verification: ProjectVerification) = with(verification) {
            VerificationResponse(id.value, revisionId.value, status.name, activateBy != null, baseCommit, imageDigest, reason, createdAt, startedAt, endedAt, progress?.let { CheckProgressResponse.from(it) })
        }
    }
}
