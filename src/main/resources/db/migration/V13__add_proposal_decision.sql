-- 사람이 제안을 어떻게 했는지. 아직 정하지 않았으면 모두 null이다. 한번 정하면 바꾸지 않는다.
alter table analysis_proposal
    -- ACCEPTED(그대로 맡겼다), EDITED(scope나 instruction을 고쳐서 맡겼다), DISCARDED(버렸다)
    add column decision   varchar(20),
    add column decided_at datetime(6),
    -- 맡겨서 만들어진 작업. 같은 작업이 이미 진행 중이었으면 그 작업이다. 버렸으면 없다.
    add column task_id    varchar(36),
    add constraint fk_analysis_proposal_task foreign key (task_id) references task (id),
    add constraint ck_analysis_proposal_decision check (decision in ('ACCEPTED', 'EDITED', 'DISCARDED')),
    add constraint ck_analysis_proposal_decided_at check ((decision is null) = (decided_at is null)),
    add constraint ck_analysis_proposal_task check ((coalesce(decision, 'DISCARDED') <> 'DISCARDED') = (task_id is not null));
