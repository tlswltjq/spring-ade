package com.ade

import com.ade.domain.AdeMode
import com.ade.domain.AgentResource
import com.ade.domain.ResourceType
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDate
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize

// 설정 ade.* 를 읽는다. 이 컴퓨터에서만 쓰는 값이라 ade-local.yml에 둔다.
@ConfigurationProperties("ade")
class AdeProperties(
    // 작업을 맡길 수 있는 저장소의 목록. 여기에 없는 저장소의 작업은 받지 않는다.
    val repositories: List<Repository> = emptyList(),
    // agent를 실행할 때 쓰는 구독과 API key.
    val resources: List<Resource> = emptyList(),
    // 에이전트를 적지 않은 작업을 맡을 에이전트의 이름. 에이전트는 API로 등록한다. mode가 app이면 적지 않아도 되고, 등록하지 않은 이름이면 서버가 등록한다.
    val defaultAgent: String? = null,
    // 이슈의 댓글로 시작한 분석을 맡을 에이전트의 이름. 없으면 댓글로는 분석하지 않는다. mode가 app이고 Anthropic의 API key가 있으면 위와 같다.
    val defaultAnalyst: String? = null,
    val github: GitHub = GitHub(),
    // worker를 끄지 않으면 필요하다. 기본값은 application.yml에 있다.
    val workspace: Workspace? = null,
    val container: Container = Container(),
    val worker: Worker = Worker(),
    val analysis: Analysis = Analysis(),
    // 프로젝트에 지시 하나를 적어 시작하는 Goal의 상한.
    val goal: Goal = Goal(),
    val triage: Triage = Triage(),
    val anthropic: Anthropic = Anthropic(),
    // 모델의 이름과 가격. API는 금액을 알려 주지 않아 여기의 값으로 계산한다.
    val modelPrices: Map<String, Price> = emptyMap(),
    // 모든 화면의 위에 보여 줄 글. 예: 체험용 서버라는 안내(demo/).
    val notice: String? = null,
    // 저장소의 등록과 로그인을 어디에 두는지. local이면 아래의 repositories와 github.token, app이면 app의 GitHub App과 DB의 프로젝트를 쓴다.
    val mode: AdeMode = AdeMode.LOCAL,
    // ade.mode가 app일 때만 쓴다.
    val app: App = App(),
    // 프로젝트가 고를 수 있는 실행 환경. 이름과 내용이다. 자주 쓰는 언어는 적지 않아도 있다(BuiltInSetups). 준비 명령은 root로 실행하므로, 화면에서 적지 않고 여기에 적은 것 가운데서만 고른다.
    val setupProfiles: Map<String, SetupProfile> = emptyMap(),
    val reviewGates: List<com.ade.domain.ReviewGate> = emptyList(),
) {
    init {
        require(reviewGates.distinctBy { it.project }.size == reviewGates.size) { "프로젝트마다 필수 리뷰 설정을 하나만 지정하세요." }
        require(reviewGates.isEmpty() || (mode == AdeMode.APP && app.id != null)) { "필수 리뷰에는 GitHub App ID가 필요합니다." }
    }

    // 나머지 ade.worker.* 는 WorkerScheduler와 ConditionalOnWorker가 직접 읽는다.
    class Worker(
        val maxInterruptions: Int = 3,
        // GitHub나 DB에 닿지 않을 때 작업을 실패로 끝내지 않고 기다리는 시간. GitHub의 호출 한도는 길어도 1시간이면 풀린다.
        val outageLimit: Duration = Duration.ofHours(2),
        // 이 서버가 함께 실행하는 작업의 수.
        val concurrency: Int = 1,
        // PR 하나에서 CI 실패를 스스로 고치는 횟수. PR을 열기 전의 검증도 이만큼 따로 고친다. 사람이 댓글로 시키면 그 뒤부터 다시 센다. 0이면 고치지 않는다.
        val maxFixes: Int = 2,
        // 작업 하나에 쓰는 추정 비용의 상한. 스스로 고치는 실행까지 모두 더한다. 사람이 다시 시키면 그때부터 새로 센다. 실행 한 번의 상한은 에이전트에 있다.
        val taskBudgetUsd: BigDecimal = BigDecimal(5),
        // 맡은 일 하나에서 agent가 사람에게 물을 수 있는 수. 사람이 다시 맡기면 새로 센다. 0이면 묻지 않는다.
        val maxQuestions: Int = 3,
        // 디스크에 이보다 적게 남으면 새 작업을 시작하지 않는다. 0이면 보지 않는다.
        val minFreeDisk: DataSize = DataSize.ofGigabytes(5),
    )

    class App(
        // 사람이 browser로 여는 이 서버의 주소. https여야 한다. 이 컴퓨터에서만 쓰면 http://localhost:8080도 된다.
        val baseUrl: String? = null,
        // GitHub App의 숫자 id와 주소에 나오는 이름.
        val id: Long? = null,
        val slug: String? = null,
        // App의 private key(PEM) 파일. 이 컴퓨터의 다른 사용자가 읽지 못하게 둔다.
        val privateKeyPath: Path? = null,
        // 로그인에 쓴다.
        val clientId: String? = null,
        val clientSecret: String? = null,
        // 없으면 webhook을 받지 않고, 설치가 바뀐 것을 주기마다 읽어 안다.
        val webhookSecret: String? = null,
        // 서버를 켠 뒤 설치를 처음 맞추기까지. 테스트만 늦춘다.
        val firstSyncDelay: Duration = Duration.ZERO,
        // 로그인할 수 있는 한 사람. GitHub의 숫자 id다. 이름은 바뀌고 남이 다시 쓸 수 있다.
        val operatorId: Long? = null,
        // 사람이 여는 GitHub의 주소. 로그인하는 곳이다.
        val webUrl: String = "https://github.com",
    )

    class SetupProfile(
        val image: String? = null,
        val setup: String? = null,
        val allowedHosts: List<String>? = null,
    )

    class Repository(
        // GitHub의 "owner/name". 대소문자까지 이 값과 같아야 한다.
        val name: String,
        // 작업 branch를 따고 PR을 보낼 기준 branch. 저장소의 기본 branch와 다를 수 있어 반드시 적는다.
        val baseBranch: String,
        // agent와 검증을 실행할 image. 없으면 ade.container.image다.
        val image: String? = null,
        // 저장소가 쓰는 언어와 도구를 설치하는 명령. image에 있는 JDK 21만 쓰면 적지 않는다.
        val setup: String? = null,
        // 라이브러리를 받을 주소. 적으면 모델 API와 이것에만 연결된다. 없으면 docker/proxy/allowed-hosts.txt의 것이다.
        val allowedHosts: List<String>? = null,
        // 에이전트를 적지 않은 이 저장소의 작업을 맡을 에이전트. 없으면 ade.default-agent다.
        val defaultAgent: String? = null,
        val checks: List<Check> = emptyList(),
    )

    class Check(
        // 저장소 안의 폴더. 저장소 전체면 "."이다.
        val paths: List<String>,
        // 바뀐 폴더 안에서 실행할 명령.
        val run: String,
        val timeLimit: Duration = Duration.ofMinutes(15),
        // paths가 기대는 폴더나 파일. 이것이 바뀌어도 실행한다.
        val dependsOn: List<String> = emptyList(),
    )

    class Resource(
        val name: String,
        val type: ResourceType,
        // 구독이면 `claude setup-token`이 만든 token, API key면 그 key. DB와 로그에 남기지 않는다. codex-subscription에는 적지 않는다.
        val credential: String? = null,
        // codex-subscription에만 적는다. 서버에서 `codex login`으로 로그인한 폴더다. 그 안의 auth.json은 Codex CLI가 쓰고 고친다.
        val loginDirectory: Path? = null,
        val concurrency: Int = 1,
        // 쓰지 않는다. 앞의 버전에서 적어 둔 파일로도 서버가 뜨게 이름만 받는다(UnknownSettings).
        val lastDay: LocalDate? = null,
        // API key에만 적는다.
        val budgetUsd: BigDecimal? = null,
        // 마지막으로 읽은 사용률이 이보다 크면 초기화될 때까지 새로 시작하지 않는다.
        val maxUtilization: Double = AgentResource.DEFAULT_MAX_UTILIZATION,
    )

    class GitHub(
        val apiUrl: String = "https://api.github.com",
        // clone하고 push하는 주소의 앞부분. 화면의 이슈와 PR link도 이 주소로 연다.
        val gitUrl: String = "https://github.com",
        // 이슈 쓰기, 코드 쓰기, PR 쓰기, Actions 읽기 권한이 필요하다. worker를 끄지 않으면 적는다.
        val token: String? = null,
    )

    class Workspace(
        // 대상 저장소의 clone과 작업 공간을 두는 폴더.
        val root: Path,
    )

    // 기본값은 docker/compose.yml의 이름과 같다.
    class Container(
        val image: String = "ade-agent",
        val network: String = "ade-agent",
        val proxyHost: String = "ade-proxy",
        val proxyPort: Int = 3128,
        val gradleVolume: String = "ade-gradle",
        val memory: String = "4g",
        val mavenCentralMirror: String? = null,
    )

    // 분석 하나의 상한. 시간과 금액의 상한은 에이전트에 있다.
    class Analysis(
        val maxModelCalls: Int = 40,
        val maxToolCalls: Int = 150,
    )

    // Goal 하나의 상한. 닿으면 사람에게 더 할지 묻는다.
    class Goal(
        // 코드를 보고 남은 일을 나누는 횟수.
        val maxRounds: Int = 5,
        val maxIssues: Int = 20,
        // 추정 비용. 나누는 것, 고치는 것, 리뷰를 모두 더한다. 이미 실행 중인 것 때문에 조금 넘을 수 있다.
        val budgetUsd: BigDecimal = BigDecimal(30),
    )

    // 이슈 자동 처리(새 이슈의 분류)의 상한.
    class Triage(
        // 프로젝트 하나에서 24시간 동안 분류하는 이슈의 수. 넘으면 나머지는 기다린다. 1 이상이어야 한다.
        val perDay: Int = 30,
    )

    class Anthropic(
        val apiUrl: String = "https://api.anthropic.com",
    )

    // token 100만 개의 가격(달러).
    class Price(
        val input: BigDecimal,
        val output: BigDecimal,
        val cacheRead: BigDecimal,
        val cacheWrite: BigDecimal,
    )
}
