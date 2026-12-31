package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentWork
import com.ade.domain.AutoMergeState
import com.ade.domain.DefaultAgents
import com.ade.domain.Turn

// 작업마다 지금 누구 차례인지(Turn)를 정하는 식. 화면마다 따로 정하면 서로 다른 말을 하므로 여기에만 둔다.
// Turn을 더할 때는 rulesOf에 줄을 넣고, 끝난 작업에도 있을 수 있는 것이면 LIVE에서도 찾게 한다. since는 domain의 TaskSummary.since와 같아야 한다.
object TurnSql {
    // 작업(t)의 이슈를 아직 보고 있는 목표. 사람이 이슈를 다시 맡겼으면 목표가 적어 둔 작업(task_id)과 다르므로 이슈의 번호로도 찾는다.
    private const val WATCHING_GOAL = "(select t.goal_id from goal_issue i where i.goal_id = t.goal_id and i.status = 'OPEN' and (i.task_id = t.id or i.issue_number = t.issue_number) limit 1)"

    // 앞의 작업이 멈춰 시작하지 못하는 작업(id)과, 거슬러 올라가 처음 만나는 멈춘 작업(root). 뒤의 뒤까지 있다. 멈춘 작업도 다른 멈춘 작업을 기다릴 수 있어 거기서 그친다. 앞의 작업이 여럿이면 root도, 거기까지 가는 길(in_goal)도 여럿일 수 있어 id마다 한 줄이 아니다.
    // in_goal은 멈춘 작업부터 여기까지 모두 같은 목표의 것이고, 기다리는 것이 모두 목표가 아직 보는 이슈의 것인지다. 그러면 목표가 정리한다(GoalProgressReader). 목표 밖의 작업에 막혔거나, 뺀 이슈를 사람이 다시 맡긴 것은 목표가 풀지 못해 사람이 푼다.
    // queued는 기다리는 작업과, 멈추지 않은 앞의 작업 하나마다 한 줄이다. distinct는 MySQL이 따로 저장해 index를 만들게 한다. 그러지 않으면 멈춘 작업마다 기다리는 작업을 모두 훑어, 천 개가 멈추면 몇 초가 걸린다.
    const val STUCK =
        """
        recursive queued (id, prior_id, goal_id) as (select distinct t.id, link.prior_id, $WATCHING_GOAL as goal_id from task t join (${TaskSql.PRIORS}) on link.task_id = t.id where t.status = 'QUEUED' and not ${TaskSql.PRIOR_STOPPED}),
        stuck (id, root, root_goal, in_goal) as (
          select t.id, prior.id, prior.goal_id, coalesce($WATCHING_GOAL = prior.goal_id, false) from task t join (${TaskSql.PRIORS}) on link.task_id = t.id where t.status = 'QUEUED' and ${TaskSql.PRIOR_STOPPED}
           union distinct
          select t.id, stuck.root, stuck.root_goal, stuck.in_goal and coalesce(t.goal_id = stuck.root_goal, false) from stuck join queued t on t.prior_id = stuck.id
        )
        """

    // ENDED가 아닐 수 있는 작업을 모두 정한 것. 끝난 작업은 쌓이기만 하므로 훑지 않는다. condition은 t를 거르는 조건이다.
    fun turnsOf(local: Boolean, defaultAgent: DefaultAgent, condition: String): String =
        """
        turns (id, project_id, turn, since) as (
          select found.id, found.project_id, found.turn,
                 case when found.turn = '${Turn.BROKEN}' then coalesce(found.after_since, found.updated_at) when found.turn in (${Turn.REVIEWS.joinToString { "'$it'" }}) then found.opened_at when found.turn = '${Turn.BLOCKS}' then coalesce(found.ended_at, found.updated_at) else found.updated_at end
            from (select t.id, t.project_id, t.updated_at, p.opened_at, p.ended_at, p.after_since, ${turnOf(local, defaultAgent)} as turn from ($LIVE) live join task t on t.id = live.id $JOINS where $condition) found
        )
        """

    private const val LIVE =
        """
        select id from task where status in ('QUEUED', 'RUNNING', 'PUSHED', 'ASKED', 'FAILED')
         union distinct select task_id from pull_request where state = 'OPEN'
         union distinct select task_id from pull_request where after_status = 'FAILED' and after_next_check_at is not null
         union distinct select root from stuck
        """

    // t에서 식에 쓸 것을 잇는다. 모두 작업마다 많아야 한 줄이다. 앞에 STUCK이 있어야 한다.
    const val JOINS =
        """
        left join pull_request p on p.task_id = t.id
        left join project_auto_merge rule on rule.project_id = t.project_id
        left join auto_merge progress on progress.task_id = t.id
        left join goal on goal.id = t.goal_id
        left join project place on place.id = t.project_id
        left join github_repository place_repository on place_repository.id = place.repository_id
        left join github_installation place_installation on place_installation.id = place_repository.installation_id
        left join (select id, min(in_goal) as in_goal from stuck group by id) stopped on stopped.id = t.id
        left join (select root, count(distinct id) as tasks from stuck where not in_goal group by root) behind on behind.root = t.id
        """

    // 기다리는 작업의 수. 목표가 정리할 것(in_goal)은 세지 않는다. 멈춘 앞의 작업이 여럿이면 하나라도 목표 밖의 것이 있을 때 사람이 풀어야 한다(stopped.in_goal).
    const val BLOCKING = "coalesce(behind.tasks, 0)"

    // 위에서부터 처음 맞는 것이다. 맞는 것이 없으면 ENDED다. local이면(ade.mode=local) 프로젝트가 없어 언제나 일을 맡는다.
    fun turnOf(local: Boolean, defaultAgent: DefaultAgent): String = rulesOf(local, defaultAgent).joinToString(" ", "case ", " else '${Turn.ENDED}' end") { (condition, turn) -> "when $condition then '$turn'" }

    // domain의 ProjectStanding.isWritable과 같아야 한다.
    fun writable(local: Boolean): String = if (local) "true" else "coalesce(place.state in ('READY', 'PAUSED') and $ACCESSIBLE, false)"

    private const val ACCESSIBLE = "place_repository.has_access and place_installation.status = 'ACTIVE'"

    private fun rulesOf(local: Boolean, defaultAgent: DefaultAgent): List<Pair<String, Turn>> {
        // 보관한 프로젝트의 것과 프로젝트로 옮기지 않은 기록은 볼 수만 있다.
        val frozen: String = if (local) "false" else "coalesce(place.state = 'ARCHIVED', true)"
        // domain의 ProjectStanding.isReady와 같아야 한다.
        val ready: String = if (local) "true" else "coalesce(place.state = 'READY' and $ACCESSIBLE, false)"
        val writable: String = writable(local)
        // 읽지 못하는 채로 오래됐거나 저장소의 권한을 잃었으면 다시 사람의 차례다.
        val takenUp = "$ready and $TAKEN_UP and not $UNREAD"
        return listOf(
            "$frozen and $OVER" to Turn.ENDED,
            frozen to Turn.PAUSED,
            // 읽지 않는 프로젝트의 것은 고쳐졌는지 알 수 없다. 스스로 병합해 자동 병합까지 멈춘 것은 그 프로젝트의 줄이 이미 알린다(InboxRepository.projects).
            "$ready and ${PullRequestSql.BROKEN_BASE} and not (progress.after_status is not null and rule.halted_reason is not null)" to Turn.BROKEN,
            // 일을 맡지 않는 프로젝트면 목표도 멈춰 있다(GoalAdvancer).
            "$GOAL_FAILED and not $ready" to Turn.PAUSED,
            GOAL_FAILED to Turn.GOAL,
            // 최종 결정권자가 Approve해, 실패했거나 취소한 작업의 PR을 자동 병합이 이어서 본다.
            "$takenUp and p.ci_status = 'RUNNING'" to Turn.CHECK,
            "$takenUp and coalesce(progress.reason = '${AutoMergeState.BASE_FAILED}', false)" to Turn.BASE,
            takenUp to Turn.MERGE,
            // 고치다 실패했어도 PR이 이미 끝났거나, 실패한 뒤 같은 일을 다른 작업이 맡았으면 할 일이 없다. 목표의 작업은 목표가 끝난 뒤 PR이 남았을 때만 사람이 본다.
            "t.status = 'FAILED' and not $PR_OVER and (($PR_OPEN and (t.goal_id is null or coalesce(goal.status not in ($UNENDED), true))) or (p.task_id is null and t.goal_id is null and not exists ($REPLACING)))" to Turn.RETRY,
            "$BLOCKING > 0 and coalesce(p.state = 'CLOSED', t.status in ('FAILED', 'CANCELED'))" to Turn.BLOCKS,
            "$BLOCKING > 0 and p.task_id is null and t.status = 'NO_CHANGES' and t.no_change_result in ${TaskSql.UNDECIDED}" to Turn.CONFIRM,
            "($OVER or t.status = 'FAILED')" to Turn.ENDED,
            "t.status = 'ASKED'" to Turn.ANSWER,
            // 멈춰 둔 프로젝트도 하던 일은 끝낸다.
            "(t.status = 'RUNNING' or (t.status = 'PUSHED' and $writable))" to Turn.WORK,
            // 일을 맡지 않는 프로젝트의 PR은 GitHub에서 읽지 않아(PullRequestRepository.findToTrack) 이미 병합했을 수 있다.
            "not $ready" to Turn.PAUSED,
            "t.status = 'QUEUED' and not ${TaskSql.GOAL_READY} and not ${TaskSql.ASKED}" to Turn.LIMIT,
            "t.status = 'QUEUED' and stopped.id is not null and stopped.in_goal" to Turn.GOAL,
            "t.status = 'QUEUED' and stopped.id is not null" to Turn.STUCK,
            "t.status = 'QUEUED' and not ${TaskSql.PRIOR_ENDED}" to Turn.AFTER,
            // 코드를 고칠 도구가 없는 에이전트의 것은 꺼낼 때 실패로 끝나므로(TaskClaimer) 여기에 들지 않는다.
            "t.status = 'QUEUED' and not $PROCEEDS and not ${registered(local, defaultAgent)}" to Turn.AGENT,
            "t.status = 'QUEUED'" to Turn.QUEUE,
            // 여기부터 열린 PR이다. 밖에서 연 것은 판정하거나 병합까지 한다(OutsidePullRequestReviewer). 충돌이나 CI의 실패도 올린 쪽이 고치고, 맡지 않기로 했으면 할 일이 없다.
            "$OUTSIDE and coalesce(rule.mode = 'OFF', true)" to Turn.ENDED,
            "$OUTSIDE and $UNREAD" to Turn.UNREAD,
            "$OUTSIDE and exists (select 1 from inquiry asked where asked.subject_kind = 'TASK' and asked.subject_id = t.id and asked.status = 'OPEN')" to Turn.ANSWER,
            "$OUTSIDE and coalesce(progress.status = 'RETURNED', false)" to Turn.AUTHOR,
            "$OUTSIDE and coalesce(progress.status = 'HELD', false)" to Turn.HELD,
            "$OUTSIDE and coalesce(progress.reason = '${AutoMergeState.BASE_FAILED}', false)" to Turn.BASE,
            "$OUTSIDE and coalesce(progress.status in ('ACTIVE', 'MERGING') or progress.reason in ('${AutoMergeState.MERGE_SOON}', '${AutoMergeState.MERGE_NEXT}'), false)" to Turn.MERGE,
            OUTSIDE to Turn.CHECK,
            // 앞의 PR이 병합되면 ADE가 충돌을 푼다. 그때까지 CI는 보지 않는다.
            "$AUTO and p.conflicted and coalesce(progress.reason = '${AutoMergeState.CONFLICT_WAITING}', false) and ${TaskSql.GOAL_READY} and not $UNREAD" to Turn.MERGE,
            // 목표의 PR은 ADE가 충돌을 풀고(ConflictFixStarter), 풀지 못하면 자동 병합이 넘긴다. 다른 PR은 자동 병합하는 프로젝트에서도 사람이 시켜야 푼다.
            "p.conflicted and not ($AUTO and t.goal_id is not null and not $HANDED)" to Turn.CONFLICT,
            // 켜져 있어도 CI를 더 고치지 않으면 사람을 기다린다(CiFixStarter. 고치기를 시작하면 바로 PR_OPENED가 아니다).
            "p.ci_status in ('FAILED', 'STOPPED')" to Turn.CI,
            "$AUTO and not $HANDED and $UNREAD" to Turn.UNREAD,
            "$AUTO and not $HANDED and not ${TaskSql.GOAL_READY}" to Turn.LIMIT,
            "coalesce(p.ci_status = 'RUNNING', false)" to Turn.CHECK,
            HANDED to Turn.HELD,
            "$AUTO and coalesce(progress.reason = '${AutoMergeState.BASE_FAILED}', false)" to Turn.BASE,
            AUTO to Turn.MERGE,
            "true" to Turn.REVIEW,
        )
    }

    // 에이전트가 없어도 나아간다. 백업에서 되살려 PR이 있는지부터 확인하거나, 에이전트가 이미 끝나 검증부터 한다(AttemptRecord.isReusableFor). 작업 공간이 지워졌는지는 알 수 없다.
    private const val PROCEEDS =
        "(exists (select 1 from restored_task r where r.task_id = t.id) or coalesce((select a.status = 'SUCCEEDED' and not a.rejected and a.fix_number = t.fix_number from task_attempt a where a.task_id = t.id order by a.attempt_number desc limit 1), false))"

    // 지금 하는 일을 맡을 에이전트의 마지막 버전이 작업용 실행기를 쓰는지. domain의 AgentReader.isRegistered와 같아야 한다. 병합 전 리뷰면 정해 둔 에이전트가 맡는다.
    private fun registered(local: Boolean, defaultAgent: DefaultAgent): String {
        val reviewer = "(select f.reviewer from task_fix f where f.task_id = t.id and f.fix_number = t.fix_number and f.kind = 'MERGE_REVIEW')"
        val ofProject: String = if (local) "null" else "(select r.agent from project_revision r where r.id = coalesce(t.revision_id, place.active_revision_id))"
        return "coalesce($reviewer, t.agent_name, $ofProject, ${defaultAgent.expression}, '') in ($TASK_AGENTS)"
    }

    private val TASK_EXECUTORS: String = AgentExecutor.entries.filter { it.work == AgentWork.TASK }.joinToString { "'$it'" }

    // 마지막 버전이 작업용 실행기를 쓰는 에이전트의 이름. t를 보지 않으므로 MySQL이 한 번만 구해 두고 작업마다 찾는다. 앞의 이름이 null이면 그러지 못해 빈 글로 바꾼다.
    private val TASK_AGENTS: String =
        "select v.agent_name from agent_version v join (select agent_name, max(version) as version from agent_version group by agent_name) latest on latest.agent_name = v.agent_name and latest.version = v.version where v.executor in ($TASK_EXECUTORS)"

    // 에이전트를 적지 않은 옛 작업을 맡을, 설정에 적은 에이전트. 설정의 글은 식에 넣지 않고 params로 넘긴다. 식을 쓰는 query마다 함께 넘긴다.
    class DefaultAgent(defaults: DefaultAgents) {
        private val each: List<Pair<String, String>> = defaults.byRepository.toList()

        val expression: String = (each.indices.map { "when t.repo = :defaultRepo$it then :defaultAgent$it" } + "when true then :defaultAgent").joinToString(" ", "case ", " end")

        val params: Map<String, String?> = each.flatMapIndexed { index, (repo, agent) -> listOf("defaultRepo$index" to repo, "defaultAgent$index" to agent) }.toMap() + ("defaultAgent" to defaults.task)
    }

    private const val UNENDED = "'ACTIVE', 'ASKING', 'LIMITED'"

    private const val PR_OPEN = "coalesce(p.state = 'OPEN', false)"

    // 스스로 병합했는데 GitHub가 아직 열려 있다고 답한 것도 끝난 PR이다.
    private const val PR_OVER = "(coalesce(p.state <> 'OPEN', false) or coalesce(progress.status = 'MERGED', false))"

    private const val OVER = "($PR_OVER or t.status = 'NO_CHANGES' or (t.status in ('CANCELED', 'PR_OPENED') and p.task_id is null))"

    // 목표가 아직 그 결과를 기다린다. 지난 회차의 것이거나 뺀 이슈면 다시 하지 않는다.
    private const val IN_GOAL =
        "(exists (select 1 from goal_issue i where i.task_id = t.id and i.status = 'OPEN') or exists (select 1 from goal_round r where r.task_id = t.id and r.round = goal.round and r.outcome is null and r.closed_at is null))"

    private const val GOAL_FAILED = "(t.status = 'FAILED' and coalesce(goal.status in ($UNENDED), false) and not $PR_OVER and ($PR_OPEN or $IN_GOAL))"

    private const val OUTSIDE = "t.kind = 'REVIEW'"

    // ADE가 연 PR 가운데 리뷰하거나 병합까지 맡은 것. 고치다 취소한 것은 보지 않는다(AutoMerger).
    private const val AUTO = "(t.status = 'PR_OPENED' and coalesce(rule.mode <> 'OFF', false))"

    private const val HANDED = "(t.status = 'PR_OPENED' and coalesce(rule.mode <> 'OFF' and progress.status = 'HELD', false))"

    // 실패했거나 취소한 뒤에 자동 병합이 다시 보고, 사람에게 넘기지 않은 PR(AutoMerger).
    private const val TAKEN_UP =
        "(t.kind <> 'REVIEW' and t.status in ('FAILED', 'CANCELED') and $PR_OPEN and coalesce(rule.mode = 'MERGE' and (not rule.goal_only or t.goal_id is not null) and progress.status in ('WAITING', 'ACTIVE', 'MERGING') and progress.updated_at > t.updated_at, false))"

    private const val UNREAD = "greatest(coalesce(progress.updated_at, p.opened_at), t.updated_at) < utc_timestamp(6) - interval 1 hour"

    // 멈춘 작업(t)의 일을 대신 맡은 작업. TaskSequencer.replaces와 같아야 한다. 이슈 전체를 맡긴 작업의 scope는 비어 있다.
    private const val OTHER_STOPPED = "coalesce(other_pr.state = 'CLOSED', other.status in ('FAILED', 'CANCELED') or coalesce(other.no_change_result in ${TaskSql.UNDECIDED}, false))"
    private const val REPLACING =
        "select 1 from task other left join pull_request other_pr on other_pr.task_id = other.id " +
            "where other.repo_key = t.repo_key and other.issue_number = t.issue_number and other.base_branch = t.base_branch and other.id <> t.id " +
            "and (other.scope = t.scope or t.scope = '' or (other.scope = '' and not $OTHER_STOPPED)) " +
            "and (other.updated_at > t.updated_at or not ($OTHER_STOPPED or other.status = 'NO_CHANGES' or coalesce(other_pr.state = 'MERGED', false)))"
}
