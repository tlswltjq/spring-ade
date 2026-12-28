-- 자원은 종류마다 하나라 실행기가 정해지면 정해진다. 에이전트마다 고르지 않는다.
alter table agent_version
    drop check ck_agent_version_selection,
    drop column selection,
    drop column resources;
