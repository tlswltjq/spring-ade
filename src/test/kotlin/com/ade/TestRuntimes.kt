package com.ade

import com.ade.domain.AgentRuntime
import com.ade.domain.ContainerPlace
import com.ade.domain.ContainerSettings
import com.ade.domain.RuntimeType

fun javaRuntime(image: String = "ade-agent") = AgentRuntime(RuntimeType.JAVA, image)

// docker/compose.yml의 network와 proxy. volume은 테스트마다 다르게 적어 받은 것을 나눈다.
fun testContainerSettings(volume: String, network: String = "ade-agent", proxy: String = "ade-proxy", concurrency: Int = 1, memory: String = "1g") = ContainerSettings(
    mapOf(
        RuntimeType.JAVA to ContainerPlace(network, proxy, volume),
        RuntimeType.NODE to ContainerPlace("$network-node", "$proxy-node", volume),
        RuntimeType.PYTHON to ContainerPlace("$network-python", "$proxy-python", volume),
    ),
    3128, concurrency, memory, mavenCentralMirror = null,
)
