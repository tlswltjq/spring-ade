package com.ade.api

import com.ade.domain.Check
import com.ade.domain.ProjectSettings
import com.ade.domain.SettingsRejectedException
import java.time.Duration

class RegisterRequest(
    val installationId: Long?,
    val githubRepoId: Long?,
)

class VersionRequest(
    val expectedVersion: Int?,
)

class VerificationRequest(
    val revisionId: String?,
    // true면 통과한 뒤 바로 그 설정으로 일을 맡기 시작한다. 없으면 확인만 한다.
    val activate: Boolean?,
)

class ActivateRequest(
    val revisionId: String?,
    val expectedVersion: Int?,
)

// 적지 않은 agent와 analyst는 서버의 기본 에이전트, setupProfile은 기본 환경이다.
class SettingsRequest(
    val expectedVersion: Int?,
    val baseBranch: String?,
    val agent: String?,
    val analyst: String?,
    // 서버의 설정(ade.setup-profiles)에 있는 이름. 설치하는 명령은 받지 않는다.
    val setupProfile: String?,
    val checks: List<CheckRequest>?,
) {
    fun toSettings(): ProjectSettings {
        if (baseBranch.isNullOrBlank() || checks == null) throw InvalidProjectRequestException()
        return ProjectSettings(baseBranch.trim(), agent?.ifBlank { null }, analyst?.ifBlank { null }, setupProfile?.ifBlank { null }, checks.map { it.toCheck() })
    }
}

class CheckRequest(
    // 저장소 안의 폴더. 저장소 전체면 "."이다. 확인할 때는 모든 폴더에서 실행한다.
    val paths: List<String>?,
    val command: String?,
    // 한 번 실행하는 시간의 상한. 없으면 15분이다.
    val timeLimitSeconds: Long?,
    // 이것이 바뀌어도 실행한다.
    val dependsOn: List<String>?,
) {
    fun toCheck(): Check {
        if (paths == null || command == null) throw InvalidProjectRequestException()
        return try {
            Check(paths, command, Duration.ofSeconds(timeLimitSeconds ?: DEFAULT_TIME_LIMIT_SECONDS), dependsOn.orEmpty())
        } catch (e: IllegalArgumentException) {
            // Check의 문구에는 입력값과 설정 파일의 이름이 있다.
            throw SettingsRejectedException("검증의 폴더는 저장소 안의 경로여야 하고(예: ., auth, services/order), 명령은 비어 있지 않아야 하고, 시간 상한은 0보다 커야 합니다. *는 쓸 수 없습니다.")
        }
    }

    companion object {
        private const val DEFAULT_TIME_LIMIT_SECONDS = 15 * 60L
    }
}

// 요청 본문에 있어야 할 값이 없다.
class InvalidProjectRequestException : RuntimeException()
