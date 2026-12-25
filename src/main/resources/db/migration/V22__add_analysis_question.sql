-- 분석이 사람에게 묻는 것. 하나라도 답이 없으면 그 분석의 제안을 맡길 수 없다.
create table analysis_question (
    analysis_id     varchar(36)  not null,
    -- 1부터 센다.
    question_number int          not null,
    question        varchar(200) not null,
    -- 고를 수 있는 것. 문자열의 목록이다.
    options         json         not null,
    -- 추천하는 선택지의 번호. 1부터 센다.
    recommended     int          not null,
    reason          varchar(300) not null,
    -- 사람의 답. 선택지를 골랐으면 그 글이다. 한번 적으면 바꾸지 않는다.
    answer          varchar(500),
    answered_at     datetime(6),
    constraint pk_analysis_question primary key (analysis_id, question_number),
    constraint fk_analysis_question_analysis foreign key (analysis_id) references analysis (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 이 제안보다 먼저 병합되어야 하는 제안의 번호. 언제나 자기보다 앞의 번호다. 없으면 null이다.
alter table analysis_proposal
    add column after_number int after evidence_files;

-- 사람이 적은 지시(4000자까지) 뒤에 질문과 답이 붙는다.
alter table task
    modify column instruction varchar(7000);
