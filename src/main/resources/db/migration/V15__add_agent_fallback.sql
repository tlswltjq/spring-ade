alter table agent_version
    -- 이 에이전트의 자원을 지금 쓸 수 없을 때 작업을 이어 맡을 에이전트. 없으면 null이고, 자원이 날 때까지 기다린다.
    add column fallback varchar(50) after resources,
    add constraint fk_agent_version_fallback foreign key (fallback) references agent (name);
