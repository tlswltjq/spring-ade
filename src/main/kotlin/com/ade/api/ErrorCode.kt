package com.ade.api

import com.ade.domain.ActiveAnalysisExistsException
import com.ade.domain.ActiveTaskExistsException
import com.ade.domain.AgentNotFoundException
import com.ade.domain.AgentNotRegisteredException
import com.ade.domain.AgentNotSuitableException
import com.ade.domain.AgentRejectedException
import com.ade.domain.AgentRejection
import com.ade.domain.AnalysisNotCancelableException
import com.ade.domain.AnalysisNotFoundException
import com.ade.domain.AnalysisNotWaitingException
import com.ade.domain.AnalysisToolNames
import com.ade.domain.AnotherTaskActiveException
import com.ade.domain.DifferentAgentException
import com.ade.domain.DifferentAnalysisAgentException
import com.ade.domain.DifferentInstructionException
import com.ade.domain.DifferentPriorTaskException
import com.ade.domain.DiscardEffectChangedException
import com.ade.domain.FixInProgressException
import com.ade.domain.GoalIssueException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InquiryAlreadyAnsweredException
import com.ade.domain.InquiryAnswerTooLongException
import com.ade.domain.InquiryNotFoundException
import com.ade.domain.InquiryOptionNotFoundException
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.GoalEndedException
import com.ade.domain.GoalInstructionLimitException
import com.ade.domain.GoalNotFoundException
import com.ade.domain.GoalNotRunnableException
import com.ade.domain.InstallationNotConfirmedException
import com.ade.domain.InstallationNotFoundException
import com.ade.domain.InstructionTooLongException
import com.ade.domain.InvalidWebhookException
import com.ade.domain.InvalidGoalException
import com.ade.domain.InvalidIssueDraftException
import com.ade.domain.IssuesUnreadableException
import com.ade.domain.LoginExpiredException
import com.ade.domain.LoginRefusedException
import com.ade.domain.MigrationConflictException
import com.ade.domain.MigrationRunningException
import com.ade.domain.PriorProposalUndecidedException
import com.ade.domain.PriorTaskRejectedException
import com.ade.domain.PriorTaskUnclearException
import com.ade.domain.ProjectBusyException
import com.ade.domain.ProjectChangedException
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectStateException
import com.ade.domain.ProposalAlreadyDecidedException
import com.ade.domain.ProposalNotFoundException
import com.ade.domain.QuestionAlreadyAnsweredException
import com.ade.domain.QuestionAnswerTooLongException
import com.ade.domain.QuestionNotFoundException
import com.ade.domain.QuestionsUnansweredException
import com.ade.domain.RecordNotMigratedException
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.RepositoryNotAllowedException
import com.ade.domain.RepositoryNotRegistrableException
import com.ade.domain.RepositoryTakenException
import com.ade.domain.RevisionNotFoundException
import com.ade.domain.RevisionNotVerifiedException
import com.ade.domain.SettingsRejectedException
import com.ade.domain.SubmissionKeyReusedException
import com.ade.domain.TaskNotAcceptableException
import com.ade.domain.TaskNotCancelableException
import com.ade.domain.TaskNotDismissibleException
import com.ade.domain.TaskNotFoundException
import com.ade.domain.TaskNotRetryableException
import com.ade.domain.VerificationNotFoundException
import com.ade.domain.WebhookDisabledException
import com.ade.domain.WebhookSignatureException
import com.ade.domain.WorkOverlapException
import com.ade.domain.WorkerDisabledException
import org.springframework.http.HttpStatus

// 서버가 돌려주는 오류 코드의 전체 목록. 한번 내보낸 코드의 뜻은 바꾸지 않는다.
// detail은 고정 문구다. 입력값이나 예외 메시지를 넣지 않는다.
enum class ErrorCode(
    val code: String,
    val status: HttpStatus,
    val detail: String,
) {
    // repo, issue, scope, instruction 가운데 모양이나 길이가 올바르지 않은 것이 있다.
    INVALID_TASK_REQUEST("ADE-001", HttpStatus.BAD_REQUEST, "repo는 owner/name, issue는 1 이상의 정수, scope는 영문 소문자·숫자·-로 50자까지, instruction은 4000자까지, after는 작업의 id 50개까지여야 합니다."),
    // 설정(ade.repositories)에 없는 저장소다.
    REPOSITORY_NOT_ALLOWED("ADE-002", HttpStatus.UNPROCESSABLE_CONTENT, "작업이나 분석을 맡길 수 있는 저장소가 아닙니다."),
    TASK_NOT_FOUND("ADE-003", HttpStatus.NOT_FOUND, "작업이 없습니다."),
    // 접수하는 동안 같은 범위의 다른 작업이 연달아 끝났다. 다시 요청하면 된다.
    TASK_SUBMIT_CONFLICT("ADE-004", HttpStatus.CONFLICT, "같은 이슈의 작업 상태가 바뀌는 중입니다. 다시 요청해 주세요."),
    // 같은 범위의 작업이 다른 지시로 진행 중이다.
    DIFFERENT_INSTRUCTION("ADE-005", HttpStatus.CONFLICT, "같은 범위의 작업이 다른 지시로 진행 중입니다. 끝난 뒤 다시 맡기거나 scope를 나눠 주세요."),
    TASK_NOT_RETRYABLE("ADE-006", HttpStatus.CONFLICT, "실패했거나 취소한 작업만 다시 맡길 수 있습니다."),
    // 다시 맡기려는 작업과 같은 범위에 새로 접수한 작업이 있다.
    ANOTHER_TASK_ACTIVE("ADE-007", HttpStatus.CONFLICT, "같은 범위의 다른 작업이 진행 중입니다."),
    TASK_NOT_CANCELABLE("ADE-008", HttpStatus.CONFLICT, "푸시를 시작했거나 이미 끝난 작업은 취소할 수 없습니다."),
    // 에이전트의 값 가운데 모양이나 길이가 올바르지 않은 것이 있다.
    INVALID_AGENT_REQUEST("ADE-009", HttpStatus.BAD_REQUEST, "에이전트의 값이 올바르지 않습니다. 이름은 영문 소문자·숫자·-로 50자까지이고, model은 반드시 적고, timeLimitMinutes는 1440까지, budgetUsd는 1000까지 소수점 아래 두 자리로 적어야 합니다."),
    AGENT_NOT_FOUND("ADE-010", HttpStatus.NOT_FOUND, "에이전트가 없습니다."),
    // 작업에 적은 에이전트나 설정(ade.default-agent)의 기본 에이전트가 등록되어 있지 않다.
    AGENT_NOT_REGISTERED("ADE-011", HttpStatus.UNPROCESSABLE_CONTENT, "맡을 에이전트가 등록되어 있지 않습니다. agent를 적지 않았으면 기본 에이전트의 설정을 확인해 주세요."),
    // 같은 범위의 작업을 다른 에이전트가 맡고 있다.
    DIFFERENT_AGENT("ADE-012", HttpStatus.CONFLICT, "같은 범위의 작업을 다른 에이전트가 맡고 있습니다. 끝난 뒤 다시 맡기거나 scope를 나눠 주세요."),
    // 실행기가 쓸 자원이 설정(ade.resources)에 없다.
    RESOURCE_NOT_REGISTERED("ADE-013", HttpStatus.UNPROCESSABLE_CONTENT, "실행기가 쓸 구독이나 API key가 없습니다. 설정(ade.resources)에 더해 주세요."),
    RESOURCE_BUDGET_TOO_SMALL("ADE-015", HttpStatus.UNPROCESSABLE_CONTENT, "자원의 예산이 한 번 실행할 때 예약하는 금액(budgetUsd의 1.2배)보다 작습니다."),
    TOOL_NOT_SUPPORTED("ADE-016", HttpStatus.UNPROCESSABLE_CONTENT, "실행기가 쓸 수 없는 도구가 있습니다. SPRING_AI의 allowedTools에는 ${AnalysisToolNames.ALL.joinToString()}만, CODEX_CLI에는 Read, Edit, Write, Bash와 Bash(명령 *)만 적을 수 있습니다. *는 끝에만 둡니다."),
    // SPRING_AI와 CODEX_CLI는 서버가 가격표로 비용을 계산한다.
    MODEL_PRICE_NOT_REGISTERED("ADE-017", HttpStatus.UNPROCESSABLE_CONTENT, "모델의 가격이 없어 비용 상한을 지킬 수 없습니다. 설정(ade.model-prices)에 가격을 더해 주세요."),
    AGENT_CHANGED("ADE-090", HttpStatus.CONFLICT, "그사이 에이전트의 새 버전이 생겼습니다. 다시 열어 확인해 주세요."),
    EXECUTOR_CHANGED("ADE-018", HttpStatus.CONFLICT, "이미 등록한 에이전트의 실행기는 바꿀 수 없습니다. 다른 이름으로 등록해 주세요."),
    // 작업이나 분석을 맡지 않는 실행기의 에이전트다. 적지 않아 고른 기본 에이전트일 수도 있다.
    AGENT_NOT_SUITABLE("ADE-019", HttpStatus.UNPROCESSABLE_CONTENT, "이 일을 맡을 수 없는 에이전트입니다. 작업은 실행기가 CLAUDE_CLI나 CODEX_CLI이고 allowedTools에 코드를 고칠 도구(예: Edit)가 있는 에이전트만, 분석은 SPRING_AI인 에이전트만 맡습니다. agent를 적지 않았으면 기본 에이전트의 설정을 확인해 주세요."),
    INVALID_ANALYSIS_REQUEST("ADE-020", HttpStatus.BAD_REQUEST, "repo는 owner/name, issue는 1 이상의 정수여야 하고, agent는 반드시 적어야 합니다."),
    ANALYSIS_NOT_FOUND("ADE-021", HttpStatus.NOT_FOUND, "분석이 없습니다."),
    DIFFERENT_ANALYSIS_AGENT("ADE-022", HttpStatus.CONFLICT, "같은 이슈의 분석을 다른 에이전트가 하고 있습니다. 끝나거나 취소한 뒤 다시 맡겨 주세요."),
    // 접수하는 동안 같은 이슈의 다른 분석이 연달아 끝났다. 다시 요청하면 된다.
    ANALYSIS_SUBMIT_CONFLICT("ADE-023", HttpStatus.CONFLICT, "같은 이슈의 분석 상태가 바뀌는 중입니다. 다시 요청해 주세요."),
    PROPOSAL_NOT_FOUND("ADE-024", HttpStatus.NOT_FOUND, "제안이 없습니다."),
    PROPOSAL_ALREADY_DECIDED("ADE-025", HttpStatus.CONFLICT, "이미 제외했거나 다른 내용으로 맡긴 제안입니다."),
    ANALYSIS_NOT_CANCELABLE("ADE-026", HttpStatus.CONFLICT, "이미 끝난 분석은 취소할 수 없습니다."),
    PRIOR_TASK_REJECTED("ADE-031", HttpStatus.UNPROCESSABLE_CONTENT, "after에 적은 작업 가운데 없거나, 저장소나 기준 브랜치가 다르거나, 이슈와 scope가 같은 것이 있습니다. 같은 이슈의 작업을 이으려면 scope를 나눠 주세요."),
    // 같은 범위의 작업이 다른 작업을 기다리거나, 기다리는 작업 없이 진행 중이다.
    DIFFERENT_PRIOR_TASK("ADE-032", HttpStatus.CONFLICT, "같은 범위의 작업이 다른 순서(after)로 진행 중입니다. 끝난 뒤 다시 맡기거나 scope를 나눠 주세요."),
    INVALID_ANSWER("ADE-033", HttpStatus.BAD_REQUEST, "option에 선택지의 번호를, text에 답을 적어야 합니다. 둘 다 적으면 text는 고른 선택지에 덧붙인 조건이고, 합쳐서 500자까지입니다."),
    QUESTION_NOT_FOUND("ADE-034", HttpStatus.NOT_FOUND, "그 번호의 질문이나 선택지가 없습니다."),
    QUESTION_ALREADY_ANSWERED("ADE-035", HttpStatus.CONFLICT, "이미 다르게 답한 질문입니다. 답을 바꾸려면 제안을 맡길 때 instruction에 적거나 새로 분석해 주세요."),
    QUESTIONS_UNANSWERED("ADE-036", HttpStatus.CONFLICT, "답하지 않은 질문이 있습니다. questions에 모두 답한 뒤 맡겨 주세요."),
    // 제안의 after를 따라간 제안이 아직 정해지지 않았다.
    PRIOR_PROPOSAL_UNDECIDED("ADE-037", HttpStatus.CONFLICT, "먼저 할 제안(after)을 아직 정하지 않았습니다. 그 제안부터 맡기거나 버리거나, after에 기다릴 작업의 id를 적어 주세요."),
    INSTRUCTION_TOO_LONG("ADE-038", HttpStatus.BAD_REQUEST, "질문과 답을 붙이면 instruction이 4000자를 넘습니다. instruction을 줄여 주세요."),
    // 화면에서만 난다. 버리기 전에 보여 준 순서가 그사이 달라졌다.
    DISCARD_EFFECT_CHANGED("ADE-088", HttpStatus.CONFLICT, "그사이 다른 제안을 정해, 제외하면 달라지는 순서가 바뀌었습니다. 아직 제외하지 않았습니다. 다시 확인해 주세요."),
    FALLBACK_NOT_SUITABLE("ADE-030", HttpStatus.UNPROCESSABLE_CONTENT, "fallback에는 이미 등록한, 작업을 맡는 다른 에이전트만 적을 수 있습니다. 코드를 고치는 에이전트에는 읽기만 하는 에이전트를 적을 수 없습니다. 따라가면 자기에게 돌아오는 연결은 안 됩니다. SPRING_AI에는 적을 수 없습니다."),

    // 이 컴퓨터의 주소로 오지 않았거나, 다른 사이트의 화면에서 보낸 요청이다(LocalRequestFilter).
    FOREIGN_REQUEST("ADE-040", HttpStatus.FORBIDDEN, "이 컴퓨터에서 localhost나 127.0.0.1로 연 화면과 명령의 요청만 받습니다."),

    // 설정 파일로 쓰던 때의 기록이고 아직 프로젝트로 옮기지 않았다(ApplyMigration).
    RECORD_NOT_MIGRATED("ADE-041", HttpStatus.CONFLICT, "프로젝트로 옮기지 않은 기록은 볼 수만 있습니다. 먼저 프로젝트로 옮겨 주세요."),
    // 옮기려는 기록에 실행 중인 작업이나 분석이 있다.
    MIGRATION_RUNNING("ADE-042", HttpStatus.CONFLICT, "실행 중인 작업이나 분석이 있어 옮길 수 없습니다. 끝나거나 취소한 뒤 다시 옮겨 주세요."),
    MIGRATION_CONFLICT("ADE-043", HttpStatus.CONFLICT, "이 연결로는 옮길 수 없습니다. 미리 보기에서 겹치는 이름이나 작업, 프로젝트의 상태를 확인해 주세요."),
    WEBHOOK_DISABLED("ADE-046", HttpStatus.NOT_FOUND, "webhook을 받지 않습니다. 받으려면 ade.app.webhook-secret을 적어 주세요."),
    // GitHub App에 적은 secret과 설정(ade.app.webhook-secret)이 다르거나, GitHub가 보낸 것이 아니다.
    WEBHOOK_SIGNATURE_INVALID("ADE-047", HttpStatus.UNAUTHORIZED, "webhook의 서명이 맞지 않습니다."),
    WEBHOOK_TOO_LARGE("ADE-048", HttpStatus.CONTENT_TOO_LARGE, "webhook이 너무 큽니다."),
    INVALID_WEBHOOK("ADE-049", HttpStatus.BAD_REQUEST, "GitHub의 webhook이 아닙니다. X-GitHub-Event와 X-GitHub-Delivery가 있고 본문이 JSON이어야 합니다."),
    // 아래는 ade.mode=app에서만 나온다.
    LOGIN_REQUIRED("ADE-050", HttpStatus.UNAUTHORIZED, "로그인하지 않았거나 로그인의 기한이 지났습니다. 다시 로그인해 주세요."),
    // 설정(ade.app.operator-id)의 사람이 아니다.
    LOGIN_REFUSED("ADE-051", HttpStatus.FORBIDDEN, "이 서버의 운영자만 로그인할 수 있습니다. GitHub에서 운영자의 계정으로 바꾼 뒤 다시 로그인해 주세요."),
    // GitHub에 닿지 않았거나, 로그인을 그만두었거나, 로그인을 시작한 화면이 오래됐다.
    GITHUB_NOT_CONFIRMED("ADE-052", HttpStatus.SERVICE_UNAVAILABLE, "GitHub에서 확인하지 못했습니다. 잠시 뒤 다시 해 주세요."),
    // 설정(ade.app.base-url)의 주소로 오지 않았거나, CSRF token이 없거나 다르다.
    UNTRUSTED_REQUEST("ADE-053", HttpStatus.FORBIDDEN, "이 서버의 주소로 연 화면에서 보낸 요청만 받습니다. 화면을 새로 연 뒤 다시 해 주세요."),
    // 설치의 id나 일회용 값(state)이 맞지 않거나, 그 사람이 볼 수 없는 설치거나, 다른 workspace의 것이다.
    INSTALLATION_NOT_CONFIRMED("ADE-054", HttpStatus.FORBIDDEN, "GitHub App의 설치를 확인하지 못했습니다. 아무것도 연결하지 않았습니다. 저장소 연결을 처음부터 다시 해 주세요."),
    // 없거나, 보는 사람의 것이 아니다. 둘을 구분해 주지 않는다.
    PROJECT_NOT_FOUND("ADE-055", HttpStatus.NOT_FOUND, "프로젝트가 없습니다."),
    PROJECT_CHANGED("ADE-056", HttpStatus.CONFLICT, "그사이 프로젝트가 바뀌었습니다. 다시 열어 확인해 주세요."),
    PROJECT_STATE_CONFLICT("ADE-057", HttpStatus.CONFLICT, "프로젝트의 지금 상태에서는 할 수 없습니다."),
    PROJECT_BUSY("ADE-058", HttpStatus.CONFLICT, "진행 중인 작업이나 분석, 목표가 있습니다. 끝나거나 취소한 뒤 보관해 주세요."),
    REVISION_NOT_VERIFIED("ADE-059", HttpStatus.CONFLICT, "마지막으로 저장한 설정이 아니거나, 그 설정의 마지막 확인이 성공하지 않았습니다. 확인한 뒤 시작해 주세요."),
    // 화면과 API에는 이 문구 대신 SettingsRejectedException의 이유를 보여 준다.
    SETTINGS_REJECTED("ADE-060", HttpStatus.UNPROCESSABLE_CONTENT, "저장할 수 없는 설정입니다."),
    INSTALLATION_NOT_FOUND("ADE-061", HttpStatus.NOT_FOUND, "연결한 GitHub App의 설치가 없습니다. 설치의 목록을 다시 열어 주세요."),
    REPOSITORY_NOT_REGISTRABLE("ADE-062", HttpStatus.UNPROCESSABLE_CONTENT, "등록할 수 없는 저장소입니다. 설치가 그 저장소를 볼 수 있어야 하고, 로그인한 사람이 저장소의 관리자여야 합니다."),
    REPOSITORY_TAKEN("ADE-063", HttpStatus.CONFLICT, "다른 곳에서 이미 등록한 저장소입니다."),
    VERIFICATION_NOT_FOUND("ADE-064", HttpStatus.NOT_FOUND, "이 프로젝트에 그 확인이 없습니다."),
    REVISION_NOT_FOUND("ADE-065", HttpStatus.NOT_FOUND, "이 프로젝트에 그 설정이 없습니다."),
    INVALID_PROJECT_REQUEST("ADE-066", HttpStatus.BAD_REQUEST, "빠진 값이 있습니다. 등록에는 installationId와 githubRepoId, 설정에는 expectedVersion과 baseBranch와 checks(paths, command), 확인에는 revisionId, 상태를 바꾸는 데는 expectedVersion이 필요합니다."),
    // 응답의 Retry-After에 기다릴 시간이 있다.
    GITHUB_UNAVAILABLE("ADE-067", HttpStatus.SERVICE_UNAVAILABLE, "GitHub에 닿지 않거나 호출 한도에 걸렸습니다. 잠시 뒤에 다시 해 주세요."),
    REPOSITORY_ACCESS_LOST("ADE-068", HttpStatus.CONFLICT, "GitHub에서 저장소를 볼 수 없습니다. App의 설치와 저장소의 권한을 확인해 주세요."),
    WORKER_DISABLED("ADE-069", HttpStatus.SERVICE_UNAVAILABLE, "이 서버는 worker를 꺼 두어 저장소를 읽을 수 없습니다(ade.worker.enabled)."),

    // 프로젝트에 일을 맡기는 요청(/api/v1/projects/{id}/tasks, /analyses)의 것이다.
    SUBMISSION_KEY_REQUIRED("ADE-070", HttpStatus.BAD_REQUEST, "Idempotency-Key header에 요청마다 다른 값을 빈칸 없는 영문·숫자·기호 100자까지로 적어야 합니다. 같은 요청을 다시 보낼 때는 같은 값을 씁니다."),
    SUBMISSION_KEY_REUSED("ADE-071", HttpStatus.CONFLICT, "같은 Idempotency-Key로 다른 내용을 이미 접수했습니다. 새 요청이면 새 값을 적어 주세요."),
    ISSUES_UNREADABLE("ADE-072", HttpStatus.UNPROCESSABLE_CONTENT, "GitHub에서 이슈를 읽을 수 없습니다. App의 권한과 저장소가 이슈를 쓰는지 확인해 주세요."),
    INVALID_PROJECT_WORK("ADE-073", HttpStatus.BAD_REQUEST, "issueNumber는 1 이상의 정수, scope는 영문 소문자·숫자·-로 50자까지, instruction은 4000자까지, afterTaskId는 작업의 id 50개까지여야 합니다."),
    FIX_IN_PROGRESS("ADE-074", HttpStatus.CONFLICT, "같은 범위의 작업이 이미 연 PR을 고치는 중입니다. 해당 PR에 요청할 내용이면 PR에 /ade로 시작하는 댓글을 작성하고, 새 작업이면 수정이 끝난 뒤에 다시 맡겨 주세요."),
    PRIOR_TASK_CIRCULAR("ADE-075", HttpStatus.CONFLICT, "선행 작업이 이 이슈의 작업을 기다리고 있어 서로를 기다리게 됩니다. 순서를 빼고 다시 맡겨 주세요."),

    INVALID_INQUIRY_ANSWER("ADE-076", HttpStatus.BAD_REQUEST, "option에 선택지의 번호를, text에 답을 적어야 합니다. 둘 다 적으면 text는 고른 선택지에 덧붙인 조건이고, 합쳐서 2000자까지입니다."),
    INQUIRY_NOT_FOUND("ADE-077", HttpStatus.NOT_FOUND, "질문이 없습니다."),
    INQUIRY_OPTION_NOT_FOUND("ADE-078", HttpStatus.BAD_REQUEST, "그 번호의 선택지가 없습니다."),
    // 화면, API, GitHub의 댓글 가운데 먼저 온 답이 있다.
    INQUIRY_ALREADY_ANSWERED("ADE-079", HttpStatus.CONFLICT, "먼저 온 다른 답이 있습니다. 그 답으로 이어서 하고 있어 바꿀 수 없습니다."),
    INQUIRY_WITHDRAWN("ADE-080", HttpStatus.CONFLICT, "물은 일이 끝나거나 취소되어 답이 필요 없습니다."),
    // 무엇과 겹치는지는 ApiExceptionHandler가 덧붙인다.
    WORK_OVERLAP("ADE-089", HttpStatus.CONFLICT, "이 이슈에 이미 맡긴 일과 겹칩니다. 보고도 따로 맡기려면 아래의 값을 모두 acknowledged에 적어 다시 보내 주세요."),
    TASK_NOT_DISMISSIBLE("ADE-086", HttpStatus.CONFLICT, "실패한 작업만 그만둘 수 있습니다. 그사이 상태가 바뀌었습니다."),
    TASK_NOT_ACCEPTABLE("ADE-092", HttpStatus.CONFLICT, "바꿀 것이 없다고 끝났지만 확인되지 않은 작업만 끝난 것으로 할 수 있습니다."),
    // 질문만 낸 분석을 이어 가거나 그만두려는데 그럴 분석이 아니다.
    ANALYSIS_NOT_WAITING("ADE-087", HttpStatus.CONFLICT, "답을 기다리는 분석이 아닙니다. 그사이 같은 이슈를 새로 분석했거나 작업으로 맡겼을 수 있습니다."),

    // 프로젝트에 지시를 적어 시작하는 Goal(/api/v1/projects/{id}/goals)의 것이다.
    GOAL_NOT_FOUND("ADE-081", HttpStatus.NOT_FOUND, "이 프로젝트에 그 목표가 없습니다."),
    GOAL_ENDED("ADE-082", HttpStatus.CONFLICT, "이미 끝난 목표입니다."),
    INVALID_GOAL("ADE-083", HttpStatus.BAD_REQUEST, "instruction을 4000자까지 적어야 합니다."),
    GOAL_INSTRUCTION_LIMIT("ADE-093", HttpStatus.CONFLICT, "지시를 더할 수 있는 횟수를 모두 썼습니다. 목표를 멈추고 새로 시작해 주세요."),
    INVALID_ISSUE_DRAFT("ADE-094", HttpStatus.BAD_REQUEST, "이슈의 제목은 200자까지, 내용은 20,000자까지 적어 주세요. 비워 둘 수 없습니다."),
    GOAL_NOT_RUNNABLE("ADE-084", HttpStatus.CONFLICT, "멈췄거나 상한에 닿은 목표의 작업은 시작할 수 없습니다."),
    GOAL_ISSUE("ADE-085", HttpStatus.UNPROCESSABLE_CONTENT, "ADE가 여러 이슈로 나누어 하는 목표의 이슈라 작업이나 분석으로 따로 맡길 수 없습니다. 나눈 이슈에 맡겨 주세요."),

    // Spring이 컨트롤러에 닿기 전에 거절한 요청(깨진 JSON, 없는 경로, 지원하지 않는 메서드 등). 상태 코드는 Spring이 정한 것을 쓴다.
    REQUEST_REJECTED("ADE-900", HttpStatus.BAD_REQUEST, "요청을 처리할 수 없습니다. 주소, 메서드, 본문 형식을 확인해 주세요."),

    // 예상하지 못한 오류. 원인은 응답에 싣지 않고 로그에만 남긴다.
    INTERNAL_ERROR("ADE-999", HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다."),
    ;

    companion object {
        // 기능이 거절한 이유에 맞는 코드. 예상하지 못한 예외면 null이다. API와 화면이 함께 쓴다.
        fun of(e: Exception): ErrorCode? = when (e) {
            is InvalidTaskRequestException -> INVALID_TASK_REQUEST
            is RepositoryNotAllowedException -> REPOSITORY_NOT_ALLOWED
            is TaskNotFoundException -> TASK_NOT_FOUND
            is ActiveTaskExistsException -> TASK_SUBMIT_CONFLICT
            is DifferentInstructionException -> DIFFERENT_INSTRUCTION
            is TaskNotRetryableException -> TASK_NOT_RETRYABLE
            is AnotherTaskActiveException -> ANOTHER_TASK_ACTIVE
            is TaskNotCancelableException -> TASK_NOT_CANCELABLE
            is TaskNotDismissibleException -> TASK_NOT_DISMISSIBLE
            is TaskNotAcceptableException -> TASK_NOT_ACCEPTABLE
            is WorkOverlapException -> WORK_OVERLAP
            is InvalidAgentRequestException -> INVALID_AGENT_REQUEST
            is AgentNotFoundException -> AGENT_NOT_FOUND
            is AgentNotRegisteredException -> AGENT_NOT_REGISTERED
            is AgentNotSuitableException -> AGENT_NOT_SUITABLE
            is DifferentAgentException -> DIFFERENT_AGENT
            is PriorTaskRejectedException -> PRIOR_TASK_REJECTED
            is DifferentPriorTaskException -> DIFFERENT_PRIOR_TASK
            is GoalIssueException -> GOAL_ISSUE
            is FixInProgressException -> FIX_IN_PROGRESS
            is PriorTaskUnclearException -> PRIOR_TASK_CIRCULAR
            is InvalidAnalysisRequestException -> INVALID_ANALYSIS_REQUEST
            is AnalysisNotFoundException -> ANALYSIS_NOT_FOUND
            is DifferentAnalysisAgentException -> DIFFERENT_ANALYSIS_AGENT
            is ActiveAnalysisExistsException -> ANALYSIS_SUBMIT_CONFLICT
            is AnalysisNotCancelableException -> ANALYSIS_NOT_CANCELABLE
            is AnalysisNotWaitingException -> ANALYSIS_NOT_WAITING
            is ProposalNotFoundException -> PROPOSAL_NOT_FOUND
            is ProposalAlreadyDecidedException -> PROPOSAL_ALREADY_DECIDED
            is DiscardEffectChangedException -> DISCARD_EFFECT_CHANGED
            is InvalidAnswerException, is QuestionAnswerTooLongException -> INVALID_ANSWER
            is QuestionNotFoundException -> QUESTION_NOT_FOUND
            is QuestionAlreadyAnsweredException -> QUESTION_ALREADY_ANSWERED
            is QuestionsUnansweredException -> QUESTIONS_UNANSWERED
            is PriorProposalUndecidedException -> PRIOR_PROPOSAL_UNDECIDED
            is InstructionTooLongException -> INSTRUCTION_TOO_LONG
            is RecordNotMigratedException -> RECORD_NOT_MIGRATED
            is MigrationRunningException -> MIGRATION_RUNNING
            is MigrationConflictException -> MIGRATION_CONFLICT
            is WebhookDisabledException -> WEBHOOK_DISABLED
            is WebhookSignatureException -> WEBHOOK_SIGNATURE_INVALID
            is WebhookTooLargeException -> WEBHOOK_TOO_LARGE
            is InvalidWebhookException -> INVALID_WEBHOOK
            is LoginExpiredException -> LOGIN_REQUIRED
            is LoginRefusedException -> LOGIN_REFUSED
            is InstallationNotConfirmedException -> INSTALLATION_NOT_CONFIRMED
            is ProjectNotFoundException -> PROJECT_NOT_FOUND
            is ProjectChangedException -> PROJECT_CHANGED
            is ProjectStateException -> PROJECT_STATE_CONFLICT
            is ProjectBusyException -> PROJECT_BUSY
            is RevisionNotVerifiedException -> REVISION_NOT_VERIFIED
            is SettingsRejectedException -> SETTINGS_REJECTED
            is InstallationNotFoundException -> INSTALLATION_NOT_FOUND
            is RepositoryNotRegistrableException -> REPOSITORY_NOT_REGISTRABLE
            is RepositoryTakenException -> REPOSITORY_TAKEN
            is VerificationNotFoundException -> VERIFICATION_NOT_FOUND
            is RevisionNotFoundException -> REVISION_NOT_FOUND
            is InvalidProjectRequestException -> INVALID_PROJECT_REQUEST
            is GitHubUnavailableException -> GITHUB_UNAVAILABLE
            is RepositoryAccessLostException -> REPOSITORY_ACCESS_LOST
            is WorkerDisabledException -> WORKER_DISABLED
            is InvalidSubmissionKeyException -> SUBMISSION_KEY_REQUIRED
            is SubmissionKeyReusedException -> SUBMISSION_KEY_REUSED
            is IssuesUnreadableException -> if (e.isTemporary) GITHUB_UNAVAILABLE else ISSUES_UNREADABLE
            is InvalidProjectWorkException -> INVALID_PROJECT_WORK
            is InvalidInquiryAnswerException, is InquiryAnswerTooLongException -> INVALID_INQUIRY_ANSWER
            is InquiryNotFoundException -> INQUIRY_NOT_FOUND
            is InquiryOptionNotFoundException -> INQUIRY_OPTION_NOT_FOUND
            is InquiryAlreadyAnsweredException -> INQUIRY_ALREADY_ANSWERED
            is InquiryWithdrawnException -> INQUIRY_WITHDRAWN
            is GoalNotFoundException -> GOAL_NOT_FOUND
            is GoalEndedException -> GOAL_ENDED
            is GoalInstructionLimitException -> GOAL_INSTRUCTION_LIMIT
            is InvalidGoalException -> INVALID_GOAL
            is GoalNotRunnableException -> GOAL_NOT_RUNNABLE
            is InvalidIssueDraftException -> INVALID_ISSUE_DRAFT
            is AgentRejectedException -> when (e.rejection) {
                AgentRejection.RESOURCE_NOT_REGISTERED -> RESOURCE_NOT_REGISTERED
                AgentRejection.RESOURCE_BUDGET_TOO_SMALL -> RESOURCE_BUDGET_TOO_SMALL
                AgentRejection.TOOL_NOT_SUPPORTED -> TOOL_NOT_SUPPORTED
                AgentRejection.MODEL_PRICE_NOT_REGISTERED -> MODEL_PRICE_NOT_REGISTERED
                AgentRejection.VERSION_CHANGED -> AGENT_CHANGED
                AgentRejection.EXECUTOR_CHANGED -> EXECUTOR_CHANGED
                AgentRejection.FALLBACK_NOT_SUITABLE -> FALLBACK_NOT_SUITABLE
            }
            else -> null
        }
    }
}
