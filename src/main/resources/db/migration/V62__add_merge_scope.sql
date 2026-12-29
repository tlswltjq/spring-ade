-- 사람의 승인 없이 병합할 범위. DOCUMENTS는 문서 파일만 바꾼 T1, SMALL_CHANGES는 T1과 T2다. 이미 켠 프로젝트도 DOCUMENTS가 된다.
alter table project_auto_merge
    add column scope varchar(20) not null default 'DOCUMENTS' after goal_only,
    add constraint ck_project_auto_merge_scope check (scope in ('DOCUMENTS', 'SMALL_CHANGES'));
