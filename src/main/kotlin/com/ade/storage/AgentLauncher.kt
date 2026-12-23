package com.ade.storage

import com.ade.domain.TaskAttempt
import com.ade.domain.Workspace

// agent의 명령과 검증 명령을 띄운다. 서버는 container 안에서 띄운다(DockerAgentContainers).
interface AgentLauncher {
    // environment는 이 명령에만 넣는 환경 변수다. 인증 정보도 여기에 넣는다. 다른 process에 보이지 않게 넘긴다.
    fun start(
        attempt: TaskAttempt,
        workspace: Workspace,
        image: String,
        command: List<String>,
        environment: Map<String, String> = emptyMap(),
    ): RunningAgent
}

// 돌고 있는 명령 하나. 다 쓰면 닫는다. 닫으면 멈추지 않은 명령도 끝낸다.
interface RunningAgent : AutoCloseable {
    // 실제로 띄운 image. 이름과 id다.
    val image: String
    val process: Process

    // 신호를 명령에 보낸다. 예: INT, TERM. 이미 끝났으면 아무것도 하지 않는다.
    fun signal(signal: String)
}
