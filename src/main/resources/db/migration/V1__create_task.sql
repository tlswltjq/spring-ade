-- 작업. 저장소의 이슈 하나를 agent에 맡긴 한 번의 실행이 한 행이다. queue도 이 table이다.
-- 문자열은 byte 그대로 비교한다(utf8mb4_0900_bin). 시각은 모두 UTC다.
create table task (
    -- 앱이 만든 값("tsk_" + 16진수 32자).
    id             varchar(36)   not null,
    -- GitHub의 "owner/name".
    repo           varchar(200)  not null,
    issue_number   int           not null,
    -- 작업 branch를 따고 PR을 보낼 기준 branch. 접수할 때의 설정값이다.
    base_branch    varchar(200)  not null,
    --   QUEUED -> RUNNING -> PUSHED -> PR_OPENED, 어느 단계에서든 FAILED
    status         varchar(20)   not null,
    -- 실패한 이유. FAILED일 때만 있다.
    failure_reason varchar(1000),
    -- 열린 PR의 주소. PR_OPENED일 때만 있다.
    pr_url         varchar(500),
    created_at     datetime(6)   not null,
    updated_at     datetime(6)   not null,
    -- 진행 중인 작업이면 1, 끝난 작업이면 null이다. status에서 DB가 계산한다. 아래 유일 제약에만 쓴다.
    active         tinyint generated always as (if(status in ('QUEUED', 'RUNNING', 'PUSHED'), 1, null)) virtual,
    constraint pk_task primary key (id),
    -- 같은 저장소와 이슈에 진행 중인 작업은 하나다. 동시에 접수해도 하나만 남는다.
    -- MySQL에는 조건이 붙은 유일 제약이 없어 active를 넣어 건다. null은 서로 겹치지 않아 끝난 작업은 여럿일 수 있다.
    constraint uq_task_active unique (repo, issue_number, active),
    constraint ck_task_status check (status in ('QUEUED', 'RUNNING', 'PUSHED', 'PR_OPENED', 'FAILED')),
    constraint ck_task_issue_number check (issue_number > 0)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
