-- ADE가 연 PR과 밖에서 연 PR을 어디까지 맡는지 하나로 정한다. 자동 병합(enabled)과 외부 PR(outside)을 따로 정하던 것을 합친다.
alter table project_auto_merge
    --   OFF(리뷰하지 않는다), REVIEW(판정만 한다), MERGE(판정하고, 기준을 통과하면 병합한다)
    add column mode varchar(20) not null default 'OFF' after project_id;

-- 둘이 서로 다르던 프로젝트는 판정만 한다. 사람의 승인 없이 병합하는 PR이 늘지 않게 한다. goal_only는 그대로 두며, 이제 외부 PR에도 쓴다.
update project_auto_merge
   set mode = case when enabled and outside = 'MERGE' then 'MERGE' when not enabled and outside = 'OFF' then 'OFF' else 'REVIEW' end,
       -- 0은 규칙을 저장한 적이 없다는 뜻이다. 적힌 보호 경로 대신 지금의 기본값을 쓰므로(AutoMergeRepository) 그대로 둔다.
       version = if(version = 0, 0, version + 1);

alter table project_auto_merge
    alter column mode drop default,
    drop constraint ck_project_auto_merge_reviewer,
    drop constraint ck_project_auto_merge_outside,
    drop column enabled,
    drop column outside,
    add constraint ck_project_auto_merge_mode check (mode in ('OFF', 'REVIEW', 'MERGE')),
    add constraint ck_project_auto_merge_reviewer check (mode = 'OFF' or reviewer is not null);

-- 멈춘 이유에는 다시 맡기는 방법이 적혀 있다. 없어진 설정을 고르라고 하지 않게 바꾼다. 할 일의 순서는 기록과 견주어 정하므로(InboxRepository) 기록도 함께 바꾼다.
update project_auto_merge
   set halted_reason = replace(replace(halted_reason, ' 외부 PR은 판정만 진행합니다. 다시 병합하게 하려면 ''외부 PR''에서 ''판정하고 병합''을 선택해 주세요.', ''),
                               '문제를 수정하거나 롤백한 뒤 다시 켜 주세요.', '문제를 수정하거나 롤백한 뒤 ''판정하고 병합''을 다시 선택해 주세요.')
 where halted_reason is not null;

update project_audit
   set detail = replace(replace(detail, ' 외부 PR은 판정만 진행합니다. 다시 병합하게 하려면 ''외부 PR''에서 ''판정하고 병합''을 선택해 주세요.', ''),
                        '문제를 수정하거나 롤백한 뒤 다시 켜 주세요.', '문제를 수정하거나 롤백한 뒤 ''판정하고 병합''을 다시 선택해 주세요.')
 where action = 'AUTO_MERGE_HALTED';
