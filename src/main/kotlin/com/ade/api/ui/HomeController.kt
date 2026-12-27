package com.ade.api.ui

import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping

// 주소에 경로를 적지 않고 열었을 때.
@Controller
class HomeController(
    private val layout: LayoutInfo,
) {
    @GetMapping("/", "/ui")
    fun home(): String = "redirect:${layout.home}"
}
