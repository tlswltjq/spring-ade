package com.ade.storage

import com.ade.MySqlTestConfiguration
import com.ade.domain.AutoMergeState
import com.ade.domain.GoalObstacle
import com.ade.domain.RegisteredAgent
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper

// 행이 있는 table에 다음 migration이 적용되는지 본다. DB를 비우고 다시 만들며, 끝나면 최신 상태로 돌려놓는다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest
class TaskMigrationTest(
    @param:Autowired private val dataSource: DataSource,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @Test
    @DisplayName("V1에 있던 작업은 V2 뒤에 이슈 전체(scope 빈 문자열)를 맡긴 작업이 된다")
    fun keepsV1Tasks() {
        flyway("latest").clean()
        try {
            flyway("1").migrate()
            jdbcClient.sql(
                """
                insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values
                    ('tsk_1', 'octo/sample', 1, 'develop', 'FAILED', utc_timestamp(6), utc_timestamp(6)),
                    ('tsk_2', 'octo/sample', 1, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))
                """,
            ).update()

            flyway("2").migrate()

            val rows: List<String> = jdbcClient
                .sql("select concat_ws('|', id, status, scope, ifnull(instruction, 'null'), ifnull(active, 'null')) from task order by id")
                .query(String::class.java).list().filterNotNull()
            assertEquals(listOf("tsk_1|FAILED||null|null", "tsk_2|QUEUED||null|1"), rows)
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V7 전에 실패한 작업의 결과는 다시 쓰지 않는다")
    fun rejectsResultsOfTasksFailedBeforeV7() {
        flyway("latest").clean()
        try {
            flyway("6").migrate()
            jdbcClient.sql(
                """
                insert into task (id, repo, issue_number, base_branch, status, failure_reason, created_at, updated_at) values
                    ('tsk_1', 'octo/sample', 1, 'develop', 'FAILED', 'token', utc_timestamp(6), utc_timestamp(6)),
                    ('tsk_2', 'octo/sample', 2, 'develop', 'RUNNING', null, utc_timestamp(6), utc_timestamp(6))
                """,
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) " +
                    "select concat('att_', id), id, 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6) from task",
            ).update()

            flyway("7").migrate()

            assertEquals(
                listOf("tsk_1|1|token", "tsk_2|0|-"),
                jdbcClient.sql("select concat_ws('|', task_id, rejected, ifnull(failure_reason, '-')) from task_attempt order by task_id").query(String::class.java).list(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V9 전에 API key로 쓴 금액도 예산에서 뺀다. V10 전의 작업과 시도에는 등록한 에이전트가 없다")
    fun chargesUsageBeforeV9() {
        flyway("latest").clean()
        try {
            flyway("8").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', utc_timestamp(6), utc_timestamp(6))",
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) values " +
                    "('att_1', 'tsk_1', 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6)), " +
                    "('att_2', 'tsk_1', 2, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'SUBSCRIPTION', utc_timestamp(6)), " +
                    "('att_3', 'tsk_1', 3, 'INTERRUPTED', 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6))",
            ).update()
            jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm1', 1, 1, 0, 0, 0.5), ('att_1', 'm2', 1, 1, 0, 0, 0.25), ('att_2', 'm1', 1, 1, 0, 0, 9)").update()

            flyway("9").migrate()

            assertEquals(
                listOf("att_1|0.750000", "att_2|-", "att_3|-"),
                jdbcClient.sql("select concat_ws('|', id, ifnull(charged_usd, '-')) from task_attempt order by id").query(String::class.java).list(),
            )

            flyway("10").migrate()

            assertEquals(
                3,
                jdbcClient.sql("select count(*) from task_attempt a join task t on t.id = a.task_id where a.agent_version is null and t.agent_name is null")
                    .query(Int::class.java).single(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V16은 앞서 읽은 한도에 시도의 자원과 끝난 시각을 옮겨 적는다")
    fun copiesAttemptToQuotaInV16() {
        flyway("latest").clean()
        try {
            flyway("13").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', utc_timestamp(6), utc_timestamp(6))",
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at) values " +
                    "('att_1', 'tsk_1', 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r1', 'SUBSCRIPTION', '2026-01-01', '2026-01-02'), " +
                    "('att_2', 'tsk_1', 2, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r2', 'SUBSCRIPTION', '2026-01-03', '2026-01-04')",
            ).update()
            jdbcClient.sql(
                "insert into task_attempt_quota values ('att_1', 'five_hour', 0.1, 0.2, null, null), ('att_1', 'seven_day', 0.1, 0.2, null, null), ('att_2', 'five_hour', 0.1, 0.2, null, null)",
            ).update()

            flyway("16").migrate()

            assertEquals(
                listOf("att_1|five_hour|r1|2026-01-02", "att_1|seven_day|r1|2026-01-02", "att_2|five_hour|r2|2026-01-04"),
                jdbcClient.sql("select concat_ws('|', attempt_id, quota_window, resource_name, date(finished_at)) from task_attempt_quota order by attempt_id, quota_window")
                    .query(String::class.java).list(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V17 전에 연 PR도 따라간다")
    fun followsPullRequestsOpenedBeforeV17() {
        flyway("latest").clean()
        try {
            flyway("16").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, pr_url, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', 'https://github.com/octo/sample/pull/12', '2026-01-01', '2026-01-02'), " +
                    "('tsk_2', 'octo/sample', 2, 'develop', 'FAILED', null, '2026-01-01', '2026-01-02')",
            ).update()

            flyway("17").migrate()

            assertEquals(
                listOf("tsk_1|12|OPEN|2026-01-02"),
                jdbcClient.sql("select concat_ws('|', task_id, pr_number, state, date(opened_at)) from pull_request").query(String::class.java).list(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V19 전에 고친 CI 실패는 그대로 남고, 같은 commit을 다시 고치지 못한다. 댓글로 시킨 것은 같은 commit에도 적는다")
    fun keepsCiFixesFromBeforeV19() {
        flyway("latest").clean()
        try {
            flyway("18").migrate()
            jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02')").update()
            jdbcClient.sql("insert into task_fix (task_id, fix_number, head_commit, failed_jobs, failure_log, created_at) values ('tsk_1', 1, 'c1', 'build', 'log', '2026-01-01')").update()

            flyway("latest").migrate()

            assertEquals("CI c1", jdbcClient.sql("select concat(kind, ' ', active_ci_commit) from task_fix").query(String::class.java).single())
            assertThrows(DuplicateKeyException::class.java) {
                jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) values ('tsk_1', 2, 'CI', 'c1', 'build', 'log', '2026-01-01')").update()
            }
            val request = "insert into task_fix (task_id, fix_number, kind, head_commit, request_url, request_author, request_remarks, request_text, created_at) values ('tsk_1', ?, 'REVIEW', 'c1', 'url', 'octo', 'url', '/ade', '2026-01-01')"
            jdbcClient.sql(request).param(2).update()
            assertThrows(DuplicateKeyException::class.java) { jdbcClient.sql(request).param(3).update() }
            // 그만둔 것은 같은 commit에서도 다시 할 수 있다.
            jdbcClient.sql("update task_fix set result = 'DROPPED', finished_at = '2026-01-02' where fix_number = 2").update()
            jdbcClient.sql(request).param(3).update()
            jdbcClient.sql("update task_fix set result = 'DROPPED', finished_at = '2026-01-02' where fix_number = 1").update()
            jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) values ('tsk_1', 4, 'CI', 'c1', 'build', 'log', '2026-01-01')").update()
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V29 전의 시도가 쓴 금액은 작업의 상한에서 세지 않는다")
    fun startsBudgetAtV29() {
        flyway("latest").clean()
        try {
            flyway("28").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'QUEUED', '2026-01-01', '2026-01-02'), ('tsk_2', 'octo/sample', 2, 'develop', 'QUEUED', '2026-01-01', '2026-01-02')",
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) " +
                    "select concat('att_', n), 'tsk_1', n, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'SUBSCRIPTION', '2026-01-01' from (select 1 as n union select 2) as numbers",
            ).update()

            flyway("29").migrate()

            assertEquals(listOf("tsk_1|2", "tsk_2|0"), jdbcClient.sql("select concat_ws('|', id, budget_after_attempt) from task order by id").query(String::class.java).list())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V38 전의 작업과 고치기, 자동 병합의 규칙은 Goal과 상관없이 그대로다")
    fun keepsRecordsFromBeforeV38() {
        flyway("latest").clean()
        try {
            flyway("37").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, failure_reason, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', null, '2026-01-01', '2026-01-02'), ('tsk_2', 'octo/sample', 2, 'develop', 'FAILED', '멈췄다', '2026-01-01', '2026-01-02')",
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) values ('att_1', 'tsk_1', 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'SUBSCRIPTION', '2026-01-01')",
            ).update()
            jdbcClient.sql(
                "insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, request_url, request_author, request_remarks, request_text, reviewer, created_at) values " +
                    "('tsk_1', 1, 'CI', 'c1', 'build', 'log', null, null, null, null, null, '2026-01-01'), " +
                    "('tsk_1', 2, 'REVIEW', 'c1', null, null, 'url', 'octo', 'url', '/ade', null, '2026-01-01'), " +
                    "('tsk_1', 3, 'MERGE_REVIEW', 'c1', null, null, null, null, null, null, 'merge-reviewer', '2026-01-01')",
            ).update()
            // 규칙만 있으면 되어 프로젝트는 만들지 않는다.
            jdbcClient.sql("alter table project_auto_merge drop foreign key fk_project_auto_merge_project").update()
            jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values ('prj_1', true, 'merge-reviewer', 'SQUASH', 10, 100, '', 3, '2026-01-01')").update()

            flyway("latest").migrate()

            assertEquals(
                listOf("tsk_1|CHANGE|-|-", "tsk_2|CHANGE|-|-"),
                jdbcClient.sql("select concat_ws('|', id, kind, ifnull(goal_id, '-'), ifnull(failure_cause, '-')) from task order by id").query(String::class.java).list(),
            )
            assertEquals(1, jdbcClient.sql("select count(*) from task_attempt where limit_usd is null").query(Int::class.java).single())
            assertEquals("CI,REVIEW,MERGE_REVIEW", jdbcClient.sql("select group_concat(kind order by fix_number) from task_fix").query(String::class.java).single())
            assertEquals("1 0 3", jdbcClient.sql("select concat_ws(' ', enabled, goal_only, version) from project_auto_merge").query(String::class.java).single())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V39 전에 제안 없이 질문만 내고 끝난 분석도 답을 기다리는 분석이 된다")
    fun marksQuestionsFromBeforeV39() {
        flyway("latest").clean()
        try {
            flyway("38").migrate()
            jdbcClient.sql("insert into agent (name, created_at) values ('analyst', utc_timestamp(6))").update()
            jdbcClient.sql(
                "insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_1', 'octo/sample', 1, 'analyst', 'SUCCEEDED', '2026-01-01'), " +
                    "('ana_2', 'octo/sample', 2, 'analyst', 'SUCCEEDED', '2026-01-01'), ('ana_3', 'octo/sample', 3, 'analyst', 'SUCCEEDED', '2026-01-01')",
            ).update()
            jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) select id, 1, '무엇으로', '[]', 1, '이유' from analysis where id <> 'ana_3'").update()
            jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values ('ana_2', 1, '고친다', '이유', '[]')").update()

            flyway("39").migrate()

            assertEquals(
                listOf("ana_1|1|-", "ana_2|-|-", "ana_3|-|-"),
                jdbcClient.sql("select concat_ws('|', id, ifnull(asks_only, '-'), ifnull(dismissed_at, '-')) from analysis order by id").query(String::class.java).list(),
            )
            assertEquals(listOf("ana_1", "ana_2"), jdbcClient.sql("${ProjectSql.UNDECIDED} order by analysis_id").query(String::class.java).list())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V40 전에 저장한 검증은 통과한 것으로 두고, 무엇을 검증했는지 모르는 시도는 모르는 채로 둔다")
    fun keepsChecksFromBeforeV40() {
        flyway("latest").clean()
        try {
            flyway("39").migrate()
            jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02')").update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) values ('att_1', 'tsk_1', 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'SUBSCRIPTION', '2026-01-01')",
            ).update()
            jdbcClient.sql("insert into task_attempt_check values ('att_1', 0, 'auth', 'make')").update()

            flyway("latest").migrate()

            assertEquals("auth|make|PASSED|-", jdbcClient.sql("select concat_ws('|', directory, command, outcome, ifnull(reason, '-')) from task_attempt_check").query(String::class.java).single())
            assertEquals(1, jdbcClient.sql("select count(*) from task_attempt where verified_at is null and changed_files is null and check_skip is null").query(Int::class.java).single())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V42 전에 서버가 병합한 PR은 본 결과를 옮기고, 사람이 병합한 PR은 확인하지 않은 것으로 둔다")
    fun movesBaseCi() {
        flyway("latest").clean()
        try {
            flyway("41").migrate()
            val states: List<String?> = listOf("WATCHING", "PASSED", "FAILED", "UNKNOWN", null, "FAILED")
            states.forEachIndexed { index, after ->
                val id = "tsk_${index + 1}"
                jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02')").params(id, index + 1).update()
                jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (?, ?, 'MERGED', 0, '2026-01-01', '2026-01-02')").params(id, index + 1).update()
                if (after != null) {
                    jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, merge_commit, after_status, updated_at) values (?, 'MERGED', 'c', '2026-01-01', 1, 'm', ?, '2026-01-02')").params(id, after).update()
                }
            }

            // 고쳐진 것을 이미 보아 되돌리지 않았다.
            jdbcClient.sql("update auto_merge set revert_failure = ? where task_id = 'tsk_6'").param(AutoMergeState.BASE_RECOVERED).update()

            flyway("latest").migrate()

            assertEquals(
                listOf("m|WATCHING|2026-01-02|0", "m|PASSED|2026-01-02|0", "m|FAILED|2026-01-02|1", "m|UNKNOWN|2026-01-02|0", "-|-|-|0", "m|FAILED|2026-01-02|0"),
                jdbcClient.sql("select concat_ws('|', ifnull(merge_commit, '-'), ifnull(after_status, '-'), ifnull(date(after_since), '-'), after_next_check_at is not null) from pull_request order by task_id").query(String::class.java).list(),
            )
            assertEquals("tsk_6", jdbcClient.sql("select task_id from pull_request where after_recovered_at is not null").query(String::class.java).single())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V41은 코드가 견주는 옛 글만 새 글로 바꾼다. 사람과 agent가 쓴 글은 두고, 바꾼 글은 지금의 코드가 쓰는 글과 같다")
    fun rewordsReasonsFromBeforeV41() {
        flyway("latest").clean()
        try {
            flyway("40").migrate()
            // Goal만 있으면 되어 프로젝트와 사람은 만들지 않는다.
            jdbcClient.sql("alter table goal drop foreign key fk_goal_project, drop foreign key fk_goal_user").update()
            jdbcClient.sql(
                "insert into goal (id, project_id, instruction, base_branch, status, round, round_limit, issue_limit, budget_usd, note, created_by, created_at, updated_at) values " +
                    "('gol_1', 'prj_1', '기준 branch를 바꾼다', 'main', 'ASKING', 1, 5, 20, 30, '요구 사항은 모두 채웠다고 보았지만, 기준 branch의 CI가 통과하지 않았습니다. 어떻게 할까요?', 'usr_1', '2026-01-01', '2026-01-01')",
            ).update()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02'), ('tsk_2', 'octo/sample', 2, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02'), ('tsk_3', 'octo/sample', 3, 'develop', 'PR_OPENED', '2026-01-01', '2026-01-02')",
            ).update()
            jdbcClient.sql(
                "insert into auto_merge (task_id, status, head_commit, head_since, reason, notified, policy_version, merge_commit, after_status, revert_failure, updated_at) values " +
                    "('tsk_1', 'HELD', 'c1', '2026-01-01', '사람이 commit을 더했습니다.', 'c1 사람이 commit을 더했습니다.', 1, null, null, null, '2026-01-01'), " +
                    "('tsk_2', 'MERGED', 'c1', '2026-01-01', null, null, 1, 'm1', 'FAILED', '그사이 기준 branch의 CI가 다시 통과했습니다.', '2026-01-01'), " +
                    "('tsk_3', 'HELD', 'c1', '2026-01-01', '리뷰: 기준 branch와 다릅니다', 'c1 리뷰: 기준 branch와 다릅니다', 1, null, null, null, '2026-01-01')",
            ).update()

            flyway("41").migrate()

            assertEquals("기준 branch를 바꾼다|${GoalObstacle.BASE_CI.question}", jdbcClient.sql("select concat_ws('|', instruction, note) from goal").query(String::class.java).single())
            assertEquals(
                listOf(
                    "사람이 커밋을 더했습니다.|c1 사람이 커밋을 더했습니다.|-",
                    "-|-|${AutoMergeState.BASE_RECOVERED}",
                    "리뷰: 기준 branch와 다릅니다|c1 리뷰: 기준 branch와 다릅니다|-",
                ),
                jdbcClient.sql("select concat_ws('|', ifnull(reason, '-'), ifnull(notified, '-'), ifnull(revert_failure, '-')) from auto_merge order by task_id").query(String::class.java).list(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V45까지 올린 DB도 V46으로 올라간다. 그 전에 바꿀 것이 없다고 끝난 작업은 전처럼 끝난 것이라, 기다리던 작업이 그대로 시작할 수 있다")
    fun keepsOldNoChanges() {
        flyway("latest").clean()
        try {
            flyway("45").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, after_task_id, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'NO_CHANGES', null, '2026-01-01', '2026-01-02'), ('tsk_2', 'octo/sample', 2, 'develop', 'QUEUED', 'tsk_1', '2026-01-01', '2026-01-02')",
            ).update()

            flyway("latest").migrate()

            assertEquals("tsk_2", jdbcClient.sql("select t.id from ${TaskSql.WAITING} and ${TaskSql.PRIOR_ENDED}").query(String::class.java).single())
            assertEquals(0, jdbcClient.sql("select count(*) from ${TaskSql.PRIORS} where ${TaskSql.PRIOR_STOPPED}").query(Int::class.java).single())
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V52 전에 하나만 기다리던 작업은 V52 뒤에도 그 작업을 기다리고, Goal의 이슈가 적은 앞의 이슈도 그대로다")
    fun movesPriorsInV52() {
        flyway("latest").clean()
        try {
            flyway("48").migrate()
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, base_branch, status, after_task_id, created_at, updated_at) values " +
                    "('tsk_1', 'octo/sample', 1, 'develop', 'PR_OPENED', null, '2026-01-01', '2026-01-02'), ('tsk_2', 'octo/sample', 2, 'develop', 'FAILED', 'tsk_1', '2026-01-01', '2026-01-02'), " +
                    "('tsk_3', 'octo/sample', 3, 'develop', 'QUEUED', 'tsk_1', '2026-01-01', '2026-01-02'), ('tsk_4', 'octo/sample', 4, 'develop', 'QUEUED', 'tsk_2', '2026-01-01', '2026-01-02'), " +
                    "('tsk_5', 'octo/sample', 5, 'develop', 'QUEUED', null, '2026-01-01', '2026-01-02')",
            ).update()
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values ('tsk_1', 1, 'MERGED', 0, '2026-01-01', '2026-01-02')").update()
            // 이슈만 있으면 되어 Goal은 만들지 않는다.
            jdbcClient.sql("alter table goal_issue drop foreign key fk_goal_issue_goal").update()
            jdbcClient.sql(
                "insert into goal_issue (id, goal_id, number, round, title, body, after_number, status, created_at) values " +
                    "('gis_1', 'gol_1', 1, 1, '하나', '본문', null, 'OPEN', '2026-01-01'), ('gis_2', 'gol_1', 2, 1, '둘', '본문', 1, 'OPEN', '2026-01-01')",
            ).update()

            flyway("52").migrate()

            assertEquals(listOf("tsk_2 tsk_1", "tsk_3 tsk_1", "tsk_4 tsk_2"), jdbcClient.sql("select concat_ws(' ', task_id, prior_id) from task_prior order by task_id").query(String::class.java).list())
            assertEquals(listOf("1 []", "2 [1]"), jdbcClient.sql("select concat_ws(' ', number, after_numbers) from goal_issue order by number").query(String::class.java).list())
            // 옮긴 것으로도 전과 같은 작업을 꺼낸다. 앞의 작업이 멈춘 것은 막혀 있다.
            assertEquals(listOf("tsk_3", "tsk_5"), jdbcClient.sql("select t.id from ${TaskSql.WAITING} and ${TaskSql.PRIOR_ENDED} order by t.id").query(String::class.java).list())
            assertEquals("tsk_4 tsk_2", jdbcClient.sql("with ${TurnSql.STUCK} select concat_ws(' ', id, root) from stuck").query(String::class.java).single())
            assertEquals(
                0,
                jdbcClient.sql("select count(*) from information_schema.columns where table_schema = database() and column_name in ('after_task_id', 'after_number') and table_name in ('task', 'goal_issue')").query(Int::class.java).single(),
            )
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    @Test
    @DisplayName("V56 전에 자원을 골라 등록한 에이전트는 V56 뒤에도 나머지 값이 그대로다")
    fun dropsResourceSelectionInV56() {
        flyway("latest").clean()
        try {
            flyway("55").migrate()
            jdbcClient.sql("insert into agent (name, created_at) values ('mine', '2026-01-01'), ('other', '2026-01-01')").update()
            jdbcClient.sql(
                "insert into agent_version (agent_name, version, executor, model, role, allowed_tools, selection, resources, fallback, time_limit_seconds, budget_usd, created_at) values " +
                    "('mine', 1, 'CLAUDE_CLI', 'm1', null, '[\"Edit\"]', 'FIXED', '[\"gone\"]', null, 60, 5, '2026-01-01'), " +
                    "('mine', 2, 'CLAUDE_CLI', 'm1', '역할', '[\"Edit\"]', 'AUTOMATIC', '[]', 'other', 120, 2, '2026-01-02')",
            ).update()

            flyway("56").migrate()

            val versions: List<RegisteredAgent> = AgentRepository(jdbcClient, JsonMapper()).findVersions("mine")
            assertEquals(listOf("2 역할 [Edit] 120 2 other", "1 null [Edit] 60 5 null"), versions.map { with(it.profile) { "${it.version} $role $allowedTools ${timeLimit.toSeconds()} ${budgetUsd.toInt()} $fallback" } })
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    private fun flyway(target: String): Flyway =
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).target(target).load()
}
