package com.ade.storage

// 기다리는 작업 가운데 꺼낼 수 있는 것을 가리는 조건. 꺼낼 때와 이유를 보여 줄 때, 셀 때가 같아야 한다.
object TaskSql {
    // t는 기다리는 작업, prior는 먼저 끝나야 할 작업, prior_pr은 그 작업이 연 PR이다.
    const val WAITING =
        "task t left join task prior on prior.id = t.after_task_id left join pull_request prior_pr on prior_pr.task_id = t.after_task_id where t.status = 'QUEUED'"

    // 먼저 끝나야 할 작업이 없거나 끝났다.
    const val PRIOR_ENDED = "(t.after_task_id is null or coalesce(prior.status = 'NO_CHANGES' or prior_pr.state = 'MERGED', false))"

    // 백업에서 되살린 작업은 이미 연 PR이 있는지 확인한 뒤에 꺼낸다(RestoredTaskChecker).
    const val READY = "($PRIOR_ENDED and not exists (select 1 from restored_task r where r.task_id = t.id))"

    // 꺼낼 수 있게 된 때. 작업은 다시 기다리게 될 수 있어 상태를 바꾼 때부터 센다.
    const val READY_SINCE = "greatest(t.updated_at, coalesce(prior_pr.ended_at, prior.updated_at, t.updated_at))"
}
