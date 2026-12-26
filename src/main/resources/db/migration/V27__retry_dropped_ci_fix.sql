-- 그만둔(DROPPED) CI 고치기는 같은 commit에서 다시 할 수 있다. 백업에서 되살리면 고치지 않은 채 그만둔다.
alter table task_fix
    drop index uq_task_fix_ci_commit,
    drop column ci_commit,
    add column active_ci_commit varchar(64) generated always as (if(kind = 'CI' and (result is null or result <> 'DROPPED'), head_commit, null)) virtual,
    add constraint uq_task_fix_ci_commit unique (task_id, active_ci_commit);
