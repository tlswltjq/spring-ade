package com.ade.load

import java.sql.Connection

// 오래 쓴 서버의 DB를 흉내 낸다. 끝난 시도의 70%는 구독, 30%는 API key로 실행한 것이다. 구독의 시도에는 한도가 둘씩 있다.
class LoadData(
    private val connection: Connection,
) {
    // 앞서 넣은 것을 지우고 새로 넣는다.
    fun insert(size: LoadSize) {
        execute("set foreign_key_checks = 0")
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { execute("truncate table $it") }
        execute("set foreign_key_checks = 1")
        execute(
            """
            insert into task (id, repo, issue_number, scope, instruction, agent_name, base_branch, status, pr_url, created_at, updated_at)
            select concat('tsk_', md5(n)), 'octo/sample', n, '', repeat('지시 ', 100), if(n % 10 < 7, 'subscription', 'api'), 'develop', 'PR_OPENED',
                   'https://github.com/octo/sample/pull/1', ${ago(size.history)}, ${ago(size.history)} from (${numbers(size.history)}) numbers
            """,
        )
        execute(
            """
            insert into task_attempt (id, task_id, attempt_number, status, agent_name, agent_version, executor, model, resource_name, resource_reason, billing,
                                      started_at, finished_at, final_response, usage_complete, reserved_usd, charged_usd)
            select concat('att_', md5(n)), concat('tsk_', md5(n)), 1, 'SUCCEEDED', if(n % 10 < 7, 'subscription', 'api'), 1, 'CLAUDE_CLI', 'some-model',
                   if(n % 10 < 7, '${LoadRun.SUBSCRIPTION}', '${LoadRun.API_KEY}'), '에이전트에 적은 자원입니다.', if(n % 10 < 7, 'SUBSCRIPTION', 'API_KEY'),
                   ${ago(size.history)}, ${ago(size.history)} + interval 10 minute, repeat('응답 ', 300), true, if(n % 10 < 7, null, 1.2), if(n % 10 < 7, null, 0.5)
              from (${numbers(size.history)}) numbers
            """,
        )
        execute("insert into task_attempt_usage select id, model, 1000, 1000, 100000, 1000, 0.5 from task_attempt")
        listOf("five_hour" to 5, "seven_day" to 168).forEach { (window, hours) ->
            execute(
                "insert into task_attempt_quota select id, '$window', 0.1, 0.2, 'allowed', finished_at + interval $hours hour, resource_name, finished_at from task_attempt where resource_name = '${LoadRun.SUBSCRIPTION}'",
            )
        }
        // 기다리는 작업은 절반씩 맡는다. 오래 기다린 것부터 번갈아 있다.
        execute(
            """
            insert into task (id, repo, issue_number, scope, instruction, agent_name, base_branch, status, created_at, updated_at)
            select concat('tsk_', md5(-n)), 'octo/sample', n, 'queued', repeat('지시 ', 100), if(n % 2 = 0, 'subscription', 'api'), 'develop', 'QUEUED',
                   utc_timestamp(6) - interval ${size.queue} - n second, utc_timestamp(6) - interval ${size.queue} - n second from (${numbers(size.queue)}) numbers
            """,
        )
        // 끝난 작업의 PR은 절반이 병합됐고 절반이 닫혔다. 기다리는 작업 넷 가운데 하나는 앞의 작업이 병합된 것이고, 하나는 병합되지 않아 꺼낼 수 없다.
        execute(
            "insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) " +
                "select id, issue_number, if(issue_number % 2 = 0, 'MERGED', 'CLOSED'), 0, updated_at, updated_at from task where status = 'PR_OPENED'",
        )
        execute("insert into task_prior (task_id, prior_id) select id, concat('tsk_', md5(issue_number % 50 * 2 + if(issue_number % 8 < 2, 2, 1))) from task where status = 'QUEUED' and issue_number % 8 < 4")
        execute("analyze table task, task_prior, task_attempt, task_attempt_quota, task_attempt_usage, pull_request")
    }

    // 1부터 count까지.
    private fun numbers(count: Int): String {
        require(count <= 100_000) { "100,000개까지만 넣을 수 있습니다: $count" }
        val digits = "(select 0 as d union all select 1 union all select 2 union all select 3 union all select 4 union all select 5 union all select 6 union all select 7 union all select 8 union all select 9)"
        return "select n from (select a.d + b.d * 10 + c.d * 100 + d.d * 1000 + e.d * 10000 + 1 as n from $digits a, $digits b, $digits c, $digits d, $digits e) every where n <= $count order by n"
    }

    // 하루 50개씩 끝난 것으로 본다.
    private fun ago(history: Int): String = "utc_timestamp(6) - interval ($history - n) * 1728 + 3600 second"

    private fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }
}
