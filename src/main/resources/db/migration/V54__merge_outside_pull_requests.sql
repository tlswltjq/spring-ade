-- 밖에서 연 PR을 판정하고 병합까지 한다. 사람이 정할 것은 최종 결정권자에게 PR에서 묻는다.
alter table project_auto_merge
    --   MERGE(판정하고, 기준을 통과하면 병합한다)
    drop constraint ck_project_auto_merge_outside,
    add constraint ck_project_auto_merge_outside check (outside in ('OFF', 'REVIEW', 'MERGE')),
    -- 밖에서 연 PR을 병합할지 정할 사람의 GitHub 이름. 정하지 않았으면 null이고, 저장소의 주인이다.
    add column decision_maker varchar(100) after outside;

alter table auto_merge
    -- head_commit이 이 commit에 기준 branch를 합치기만 한 것이면, 앞에서 본 그 commit들. 한 줄에 하나고 먼저 본 것부터다. 판정과 답을 그대로 쓴다. 밖에서 연 PR에만 있다.
    add column earlier_heads text after head_commit,
    -- 지금의 변경을 병합할지 물은 것. 변경이 바뀌거나 다시 리뷰하면 null이 된다. 병합한다고 답한 것은 다시 리뷰해도 남는다. 밖에서 연 PR에만 있다.
    add column inquiry_id bigint after notified,
    -- 병합하지 않고 닫은 때. 다시 열어도 남는다. 밖에서 연 PR에만 있다.
    add column closed_at datetime(6) after updated_at,
    add constraint fk_auto_merge_inquiry foreign key (inquiry_id) references inquiry (id);

alter table inquiry
    -- 답할 수 있는 사람의 GitHub 이름. 있으면 GitHub에서는 이 사람의 답만 받는다. 없으면 일을 시킬 수 있는 사람이면 된다.
    add column decider varchar(100) after issue_number,
    -- 병합할지 물으며 함께 알린 것(규칙에 걸린 것, CI가 없는 것)을 가리는 값의 배열. 답한 뒤에 새로 생긴 것이 있는지 이것과 견준다. 글에는 에이전트가 쓴 것도 들어 있어 거기서 찾지 않는다. 다른 질문이면 null이다.
    add column told mediumtext after reason,
    -- 답한 댓글의 주소. 화면에서 답했으면 null이다.
    add column answer_url varchar(500) after answered_by;
