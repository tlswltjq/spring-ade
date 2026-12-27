-- 확인이 통과하면 바로 그 설정으로 일을 맡기 시작하게 한다. 그렇게 시킨 사람이다. 확인만 시켰으면 null이다.
alter table project_verification
    add column activate_by varchar(36) after image_digest,
    add constraint fk_project_verification_activate_by foreign key (activate_by) references ade_user (id);
