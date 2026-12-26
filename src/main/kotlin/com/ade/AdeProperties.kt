package com.ade

import com.ade.domain.AgentResource
import com.ade.domain.ResourceType
import com.ade.domain.RuntimeType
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
    // 에이전트를 적지 않은 작업을 맡을 에이전트의 이름. 에이전트는 API로 등록한다.
    val defaultAgent: String? = null,
    // 이슈의 댓글로 시작한 분석을 맡을 에이전트의 이름. 없으면 댓글로는 분석하지 않는다.
    val defaultAnalyst: String? = null,
    val github: GitHub = GitHub(),
    // worker를 끄지 않으면 필요하다. 기본값은 application.yml에 있다.
    val workspace: Workspace? = null,
    val container: Container = Container(),
    val worker: Worker = Worker(),
    val analysis: Analysis = Analysis(),
    val anthropic: Anthropic = Anthropic(),
    // 모델의 이름과 가격. API는 금액을 알려 주지 않아 여기의 값으로 계산한다.
    val modelPrices: Map<String, Price> = emptyMap(),
) {
    // 나머지 ade.worker.* 는 WorkerScheduler와 ConditionalOnWorker가 직접 읽는다.
    class Worker(
        val maxInterruptions: Int = 3,
        // GitHub나 DB에 닿지 않을 때 작업을 실패로 끝내지 않고 기다리는 시간. GitHub의 호출 한도는 길어도 1시간이면 풀린다.
        val outageLimit: Duration = Duration.ofHours(2),
        // 이 서버가 함께 실행하는 작업의 수.
        val concurrency: Int = 1,
        // PR 하나에서 CI 실패를 스스로 고치는 횟수. 사람이 댓글로 시키면 그 뒤부터 다시 센다. 0이면 고치지 않는다.
        val maxFixes: Int = 2,
        // 디스크에 이보다 적게 남으면 새 작업을 시작하지 않는다. 0이면 보지 않는다.
        val minFreeDisk: DataSize = DataSize.ofGigabytes(5),
    )

    class Repository(
        // GitHub의 "owner/name". 대소문자까지 이 값과 같아야 한다.
        val name: String,
        // 작업 branch를 따고 PR을 보낼 기준 branch. 저장소의 기본 branch와 다를 수 있어 반드시 적는다.
        val baseBranch: String,
        // agent와 검증을 실행할 환경. 저장소가 쓰는 언어를 적는다.
        val runtime: RuntimeType = RuntimeType.JAVA,
        // 따로 만든 image로 실행할 때 적는다. 없으면 runtime의 image다(ade.container).
        val image: String? = null,
        val checks: List<Check> = emptyList(),
    )

    class Check(
        // 저장소 안의 폴더. 저장소 전체면 "."이다.
        val paths: List<String>,
        // 바뀐 폴더 안에서 실행할 명령.
        val run: String,
        val timeLimit: Duration = Duration.ofMinutes(15),
    )

    class Resource(
        val name: String,
        val type: ResourceType,
        // 구독이면 `claude setup-token`이 만든 token, API key면 그 key. DB와 로그에 남기지 않는다.
        val credential: String,
        val concurrency: Int = 1,
        // 쓸 수 있는 마지막 날. 서버의 시간대로 그날이 끝날 때까지 쓴다.
        val lastDay: LocalDate? = null,
        // API key에만 적는다.
        val budgetUsd: BigDecimal? = null,
        // 마지막으로 읽은 사용률이 이보다 크면 초기화될 때까지 새로 시작하지 않는다.
        val maxUtilization: Double = AgentResource.DEFAULT_MAX_UTILIZATION,
    )

    class GitHub(
        val apiUrl: String = "https://api.github.com",
        val gitUrl: String = "https://github.com",
        // 이슈 쓰기, 코드 쓰기, PR 쓰기, Actions 읽기 권한이 필요하다. worker를 끄지 않으면 적는다.
        val token: String? = null,
    )

    class Workspace(
        // 대상 저장소의 clone과 작업 공간을 두는 폴더.
        val root: Path,
    )

    // 기본값은 docker/compose.yml의 이름과 같다. image, network, proxyHost, gradleVolume은 runtime이 java일 때의 것이다.
    class Container(
        val image: String = "ade-agent",
        val network: String = "ade-agent",
        val proxyHost: String = "ade-proxy",
        val proxyPort: Int = 3128,
        val gradleVolume: String = "ade-gradle",
        val memory: String = "4g",
        val mavenCentralMirror: String? = null,
        val node: Node = Node(),
        val python: Python = Python(),
    ) {
        fun imageOf(runtime: RuntimeType): String = when (runtime) {
            RuntimeType.JAVA -> image
            RuntimeType.NODE -> node.image
            RuntimeType.PYTHON -> python.image
        }
    }

    // runtime이 node일 때.
    class Node(
        val image: String = "ade-agent-node",
        val network: String = "ade-agent-node",
        val proxyHost: String = "ade-proxy-node",
        val volume: String = "ade-node",
    )

    // runtime이 python일 때.
    class Python(
        val image: String = "ade-agent-python",
        val network: String = "ade-agent-python",
        val proxyHost: String = "ade-proxy-python",
        val volume: String = "ade-python",
    )

    // 분석 하나의 상한. 시간과 금액의 상한은 에이전트에 있다.
    class Analysis(
        val maxModelCalls: Int = 40,
        val maxToolCalls: Int = 150,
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
