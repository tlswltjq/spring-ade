-- 화면의 말을 한국어로 맞추며 바꾼 글 가운데, 적어 둔 것과 지금의 코드를 견주는 것만 새 글로 바꾼다.
-- 그대로 두면 이미 받은 답을 버리고 다시 묻거나(Goal.note), 풀린 병합을 실패로 보이거나(BASE_RECOVERED), PR에 같은 이유를 또 댓글로 단다(notified).
create temporary table reworded (
    old_text varchar(200) not null,
    new_text varchar(200) not null
) character set utf8mb4 collate utf8mb4_0900_bin;

insert into reworded (old_text, new_text) values
    ('프로젝트의 기준 branch가 바뀌었습니다. 새 기준 branch에서 계속할까요?', '프로젝트의 기준 브랜치가 바뀌었습니다. 새 기준 브랜치에서 계속할까요?'),
    ('요구 사항은 모두 채웠다고 보았지만, 기준 branch의 CI가 통과하지 않았습니다. 어떻게 할까요?', '요구 사항은 모두 채웠다고 보았지만, 기준 브랜치의 CI가 통과하지 않았습니다. 어떻게 할까요?'),
    ('두 바퀴 동안 병합한 것이 없습니다. 더 해 볼까요?', '두 회차 동안 병합한 것이 없습니다. 더 해 볼까요?'),
    ('기준 branch의 CI가 실패해 있어 고쳐질 때까지 병합하지 않습니다.', '기준 브랜치의 CI가 실패해 있어 고쳐질 때까지 병합하지 않습니다.'),
    ('그사이 기준 branch의 CI가 다시 통과했습니다.', '그사이 기준 브랜치의 CI가 다시 통과했습니다.'),
    ('사람이 기준 branch를 합쳤습니다.', '사람이 기준 브랜치를 합쳤습니다.'),
    ('PR의 기준 branch가 작업을 맡길 때와 다릅니다.', 'PR의 기준 브랜치가 작업을 맡길 때와 다릅니다.'),
    ('사람이 commit을 더했습니다.', '사람이 커밋을 더했습니다.'),
    ('submodule이 가리키는 commit을 바꿨습니다.', 'submodule이 가리키는 커밋을 바꿨습니다.'),
    ('기준 branch와 충돌합니다. PR에 `/ade`라고', '기준 브랜치와 충돌합니다. PR에 `/ade`라고'),
    ('GitHub에 기준 branch를 합치게 했지만 합쳐지지 않았습니다.', 'GitHub에 기준 브랜치를 합치게 했지만 합쳐지지 않았습니다.'),
    ('기준 branch를 합치지 못했습니다(', '기준 브랜치를 합치지 못했습니다('),
    ('GitHub가 기준 branch를 합치고 있습니다.', 'GitHub가 기준 브랜치를 합치고 있습니다.'),
    ('이 PR이 속한 Goal이 끝났거나 멈췄습니다.', '이 PR이 속한 목표가 끝났거나 멈췄습니다.'),
    ('이 PR이 속한 Goal이 상한에 닿아 더 할지 답을 기다립니다.', '이 PR이 속한 목표가 상한에 닿아 더 할지 답을 기다립니다.'),
    ('이 PR이 속한 Goal에 리뷰할 금액이 남지 않았습니다.', '이 PR이 속한 목표에 리뷰할 금액이 남지 않았습니다.'),
    ('끝난 Goal의 작업을 다시 맡겨 Goal에서 빠졌습니다. 이 프로젝트에서는 Goal의 PR만', '끝난 목표의 작업을 다시 맡겨 목표에서 빠졌습니다. 이 프로젝트에서는 목표의 PR만');

update goal g join reworded r on g.note = r.old_text set g.note = r.new_text;
update inquiry i join reworded r on i.question = r.old_text set i.question = r.new_text;
update auto_merge a join reworded r on instr(a.reason, r.old_text) > 0 set a.reason = replace(a.reason, r.old_text, r.new_text);
update auto_merge a join reworded r on instr(a.notified, r.old_text) > 0 set a.notified = replace(a.notified, r.old_text, r.new_text);
update auto_merge a join reworded r on a.revert_failure = r.old_text set a.revert_failure = r.new_text;

drop temporary table reworded;
