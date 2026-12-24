package com.ade.domain

// 모델이 부를 수 있는 도구. inputSchema는 JSON Schema다.
class ToolSpec(val name: String, val description: String, val inputSchema: String)

// 모델이 고른 도구 호출. arguments는 JSON이다.
class ToolCall(val id: String, val name: String, val arguments: String)
