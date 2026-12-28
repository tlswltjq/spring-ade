package com.ade.storage

// 기다리는 작업 가운데 꺼낼 수 있는 것을 가리는 조건. 꺼낼 때와 이유를 보여 줄 때, 셀 때가 같아야 한다.
object TaskSql {
    // t는 기다리는 작업, prior는 먼저 끝나야 할 작업, prior_pr은 그 작업이 연 PR이다.
    const val WAITING =
        "task t left join task prior on prior.id = t.after_task_id left join pull_request prior_pr on prior_pr.task_id = t.after_task_id where t.status = 'QUEUED'"

    // 바꿀 것이 없다고 끝났지만 확인되지 않아 사람이 정해야 하는 것. domain의 NoChangeResult.opensFollowers가 false인 것과 같아야 한다.
    const val UNDECIDED = "('EXPLAINED', 'UNCONFIRMED')"

    // 먼저 끝나야 할 작업이 바꿀 것이 없었고, 그대로 끝난 것으로 봐도 된다.
    const val PRIOR_UNCHANGED = "(prior.status = 'NO_CHANGES' and coalesce(prior.no_change_result, '') not in $UNDECIDED)"

    // 먼저 끝나야 할 작업이 없거나 끝났다. PriorTask.isDone과 같아야 한다.
    const val PRIOR_ENDED = "(t.after_task_id is null or coalesce($PRIOR_UNCHANGED or prior_pr.state = 'MERGED', false))"

    // 앞의 작업이 멈춰, 그대로 두면 끝나지 않는다. domain의 PriorTask.isStopped와 같아야 한다.
    const val PRIOR_STOPPED = "coalesce(prior_pr.state = 'CLOSED', prior.status in ('FAILED', 'CANCELED') or coalesce(prior.no_change_result in $UNDECIDED, false))"

    // 일을 맡는 프로젝트의 것만 꺼낸다. 설정 파일에 적은 저장소를 쓰면(ade.mode=local) 가리지 않는다. parameter :local을 넣는다.
    private const val PROJECT_READY = "(:local or t.project_id in (${ProjectSql.READY_IDS}))"

    // 속한 Goal이 멈추거나 상한에 닿지 않았다. 바뀐 지시에 맞추는 동안에는 나누는 작업만 한다. domain의 GoalGate와 같아야 한다. t만 있으면 된다.
    const val GOAL_READY = "(t.goal_id is null or t.goal_id in (select g.id from goal g where g.status in ('ACTIVE', 'ASKING') and (g.revising_since is null or t.kind = 'PLAN')))"

    // 사람이 PR에 댓글로 시킨 것. Goal이 멈췄어도 한다. domain의 GoalGate와 같아야 한다.
    const val ASKED = "exists (select 1 from task_fix f where f.task_id = t.id and f.fix_number = t.fix_number and f.kind = 'REVIEW')"

    // 백업에서 되살린 작업은 이미 연 PR이 있는지 확인한 뒤에 꺼낸다(RestoredTaskChecker).
    const val READY = "($PRIOR_ENDED and $PROJECT_READY and ($GOAL_READY or $ASKED) and not exists (select 1 from restored_task r where r.task_id = t.id))"

    // 꺼낼 수 있게 된 때. 작업은 다시 기다리게 될 수 있어 상태를 바꾼 때부터 센다. 앞의 것을 사람이 끝난 것으로 했으면 그때부터다.
    const val READY_SINCE = "greatest(t.updated_at, coalesce(prior_pr.ended_at, prior.no_change_accepted_at, prior.updated_at, t.updated_at))"
}
