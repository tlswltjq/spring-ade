package com.ade

import com.ade.domain.AgentRuntime
import com.ade.domain.ContainerSettings

fun testRuntime(image: String = "ade-agent") = AgentRuntime(image)

// docker/compose.yml의 network와 proxy. volume은 테스트마다 다르게 적어 받은 것을 나눈다.
fun testContainerSettings(volume: String, network: String = "ade-agent", proxy: String = "ade-proxy", concurrency: Int = 1, memory: String = "1g") =
    ContainerSettings(network, proxy, 3128, volume, concurrency, memory, mavenCentralMirror = null)
