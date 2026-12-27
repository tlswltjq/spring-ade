package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.api.ErrorCode
import com.ade.api.GitHubLogin
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam

// 로그인하는 화면. 누르면 GitHub로 갔다가 돌아온다(LoginSecurity).
@Controller
@ConditionalOnAppMode
class LoginPageController {
    // error는 로그인하지 못한 이유(ErrorCode)다. 아는 코드만 보여 준다.
    @GetMapping("/login")
    fun show(@RequestParam(required = false) error: String?, model: Model): String {
        model.addAttribute("start", GitHubLogin.START_PATH)
        model.addAttribute("error", ErrorCode.entries.find { it.code == error }?.detail)
        return "ui/login"
    }
}
