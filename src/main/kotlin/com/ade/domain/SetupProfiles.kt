package com.ade.domain

// 프로젝트가 고를 수 있는 실행 환경. 서버의 설정(ade.setup-profiles)에 적은 것과 서버에 들어 있는 것(BuiltInSetups)이다. AdeConfiguration에서 만든다.
// 준비 명령은 root로 실행하고 밖으로 나가는 길도 막지 않는다. 그래서 서버를 관리하는 사람이 설정에 적은 것과 서버의 코드에 있는 것만 쓰고, 화면이나 저장소에서 온 명령은 받지 않는다.
class SetupProfiles(
    // 고르지 않았을 때의 환경.
    val default: AgentRuntime,
    val configured: Map<String, AgentRuntime>,
    builtIn: Map<String, AgentRuntime> = emptyMap(),
) {
    init {
        // table의 column에 맞춘다.
        require(configured.keys.all { it.isNotBlank() && it.length <= MAX_NAME_LENGTH }) { "ade.setup-profiles의 이름은 비어 있지 않은 ${MAX_NAME_LENGTH}자까지의 글이어야 합니다." }
    }

    // 이름이 같으면 설정에 적은 것을 쓴다.
    val all: Map<String, AgentRuntime> = configured + (builtIn - configured.keys)

    // 없는 이름이면 null이다. java-17+node-24처럼 이어 적으면 모두 설치한다. image가 서로 다르면 함께 쓸 수 없다.
    fun find(name: String?): AgentRuntime? = when {
        name == null -> default
        name in all -> all[name]
        name.length > MAX_NAME_LENGTH || JOIN !in name -> null
        else -> name.split(JOIN).map { all[it] ?: return null }.takeIf { runtimes -> runtimes.distinctBy { it.image }.size == 1 }?.let { BuiltInSetups.join(it) }
    }

    // 함께 쓸 때의 이름.
    fun join(names: List<String>): String = names.joinToString(JOIN)

    companion object {
        private const val MAX_NAME_LENGTH = 50
        private const val JOIN = "+"
    }
}
