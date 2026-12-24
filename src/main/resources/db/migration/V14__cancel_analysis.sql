-- 분석의 취소. 기다리는 분석은 바로 CANCELED가 되고, 실행 중인 분석은 취소를 받아 두었다가 멈추면 CANCELED가 된다.
alter table analysis
    -- 실행 중에 취소를 받았다. 받은 분석은 제안을 냈거나 서버가 멈췄어도 CANCELED로 끝난다.
    add column cancel_requested boolean not null default false,
    drop check ck_analysis_status,
    add constraint ck_analysis_status check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'INTERRUPTED', 'CANCELED'));
