package com.ade.domain

// 프로젝트가 고를 수 있는 실행 환경. 설정 ade.setup-profiles에서 만든다(AdeConfiguration).
// 준비 명령은 root로 실행하고 밖으로 나가는 길도 막지 않는다. 그래서 서버를 관리하는 사람이 설정에 적은 것만 쓰고, 화면이나 저장소에서 온 명령은 받지 않는다.
class SetupProfiles(
    // 고르지 않았을 때의 환경.
    val default: AgentRuntime,
    val all: Map<String, AgentRuntime>,
) {
    init {
        // table의 column에 맞춘다.
        require(all.keys.all { it.isNotBlank() && it.length <= MAX_NAME_LENGTH }) { "ade.setup-profiles의 이름은 비어 있지 않은 ${MAX_NAME_LENGTH}자까지의 글이어야 합니다." }
    }

    // 없는 이름이면 null이다.
    fun find(name: String?): AgentRuntime? = if (name == null) default else all[name]

    companion object {
        private const val MAX_NAME_LENGTH = 50
    }
}
