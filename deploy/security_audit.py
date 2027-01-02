"""설치 서버 관리자가 실행하는 읽기 전용 프로젝트 진단입니다."""
import getpass
import http.client
import json
import os
import re
import subprocess
import sys
import warnings
from collections import Counter
from datetime import datetime, timezone
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import HTTPRedirectHandler, Request, build_opener


class Unknown(Exception):
    """보고서에 표시해도 되는 고정된 사유만 담습니다."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def github(repo, token):
    opener = build_opener(NoRedirect())
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "ade-security-audit"}
    if token:
        headers["Authorization"] = "Bearer " + token

    def fetch(path):
        # 리디렉션과 페이지 링크를 따라 다른 호스트로 인증 정보를 보내지 않습니다.
        request = Request("https://api.github.com/repos/" + repo + path, headers=headers)
        try:
            with opener.open(request, timeout=10) as response:
                if response.status != 200:
                    raise Unknown("HTTP %d" % response.status)
                return json.loads(response.read())
        except HTTPError as exc:
            exc.close()
            reason = "HTTP %d" % exc.code
            if exc.code == 429 or exc.headers.get("X-RateLimit-Remaining") == "0":
                reason += " 요청 한도 도달"
            elif exc.code >= 500:
                reason += " GitHub 서버 오류"
            elif exc.code == 401:
                reason += " 인증 실패"
            raise Unknown(reason) from None
        except (http.client.HTTPException, OSError, ValueError, RecursionError):
            raise Unknown("통신 또는 응답 해석 실패") from None

    return fetch


def running_database():
    # systemd가 서비스 시작마다 새로 부여한 ID와 일치하는 기록만 사용합니다.
    try:
        invocation = subprocess.run(
            ["systemctl", "show", "ade.service", "--property=InvocationID", "--value"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5, check=True, text=True,
        ).stdout.strip()
        if not re.fullmatch("[0-9a-f]{32}", invocation):
            return None
        fd = os.open("/run/ade-audit/database", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, encoding="ascii") as marker:
            recorded, uuid = marker.read(100).split()
        if recorded == invocation and re.fullmatch(r"[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", uuid):
            return invocation, uuid
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return None


def verified_settings(repo):
    identity = running_database()
    if not identity:
        return None
    result = settings(repo, identity[1])
    return result if running_database() == identity else None


def settings(repo, uuid):
    # DB 대조와 설정 조회를 한 문장으로 처리합니다. SQL에는 16진수만 삽입합니다.
    sql = """
        select g.id, p.state, coalesce(f.mode,'OFF'), coalesce(a.mode,'OFF'),
               coalesce(a.goal_only,0), coalesce(a.scope,'DOCUMENTS'), a.halted_reason is not null
        from ade.github_repository g join ade.project p on p.repository_id=g.id
        left join ade.project_issue_flow f on f.project_id=p.id
        left join ade.project_auto_merge a on a.project_id=p.id
        where hex(lower(g.full_name))='%s' and g.has_access=1
          and hex(@@server_uuid)='%s' limit 2
    """ % (repo.lower().encode("ascii").hex().upper(), uuid.encode("ascii").hex().upper())
    try:
        result = subprocess.run(
            ["runuser", "-u", "ade", "--", "env", "HOME=/home/ade", "docker", "compose",
             "-f", "docker/compose.yml", "exec", "-T", "-e", "MYSQL_PWD=ade", "db",
             "mysql", "--user=ade", "-Ne", sql],
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            timeout=15, check=True, text=True)
        return result.stdout.strip()
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def field(value):
    if not isinstance(value, str) or not value.strip() or not value.isprintable():
        raise Unknown("항목 누락 또는 잘못된 값")
    return value


def flag(value):
    if not isinstance(value, bool):
        raise Unknown("설정값 누락")
    return "켜짐" if value else "꺼짐"


def items(values):
    if not isinstance(values, list):
        raise Unknown("목록 미확인")
    return values


def names(values):
    return ", ".join(sorted(set(field(v) for v in values))) or "없음"


def pages(fetch, path):
    for page in range(1, 101):
        batch = items(fetch(path + "?per_page=100&page=%d" % page))
        yield from batch
        if len(batch) < 100:
            return
    raise Unknown("목록 조회 한도 초과")


def collaborators(fetch):
    counts = Counter(field(user["role_name"]) for user in pages(fetch, "/collaborators"))
    return ", ".join("%s %d명" % pair for pair in sorted(counts.items())) or "없음"


def ruleset(fetch, branch):
    rules = list(pages(fetch, "/rules/branches/" + branch))
    kinds = names(rule["type"] for rule in rules)
    checks = [check["context"] for rule in rules if rule["type"] == "required_status_checks"
              for check in items(rule["parameters"]["required_status_checks"])]
    return "%s · 필수 상태 검사 %s" % (kinds, names(checks))


def protection(fetch, branch):
    path = "/branches/" + branch
    state = fetch(path)["protected"]
    if state is False:
        return "보호 꺼짐 · 기존 브랜치 보호 필수 상태 검사 없음"
    if state is not True:
        raise Unknown("보호 여부 미확인")
    try:
        policy = fetch(path + "/protection")
        if not isinstance(policy, dict) or not policy:
            raise Unknown("보호 설정 응답 오류")
        checks = policy.get("required_status_checks")
        contexts = [] if checks is None else items(checks["contexts"])
        return "보호 켜짐 · 기존 브랜치 보호 필수 상태 검사 " + names(contexts)
    except (KeyError, TypeError, AttributeError):
        raise Unknown("보호 켜짐 · 기존 브랜치 보호 상세 미확인") from None
    except Unknown as exc:
        raise Unknown("보호 켜짐 · 기존 브랜치 보호 상세 " + str(exc)) from None


def interactions(fetch):
    value = fetch("/interaction-limits")
    if value == {}:
        return "저장소 자체 제한 없음"
    return field(value["limit"]) + " · 만료 " + field(value.get("expires_at") or "미확인")


def workflow(fetch):
    policy = fetch("/actions/permissions/workflow")
    return "%s · PR 승인 허용 %s" % (field(policy["default_workflow_permissions"]),
                                   flag(policy["can_approve_pull_request_reviews"]))


def report(fetch, read_project):
    def row(source, title, read, advice):
        try:
            value = read()
        except (Unknown, KeyError, TypeError, AttributeError, ValueError) as exc:
            reason = str(exc) if isinstance(exc, Unknown) else "응답 형식 미확인"
            value = "미확인 (%s)" % reason
            advice = "값을 확인할 수 없습니다. 접근 범위와 응답 상태를 확인하세요. " + advice
        stamp = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")
        print("[%s · %s] %s — %s\n  %s" % (stamp, source, title, value, advice))

    try:
        meta = fetch("")
        if not isinstance(meta, dict):
            raise Unknown("저장소 정보 형식 오류")
        error = "항목 누락"
    except Unknown as exc:
        meta, error = {}, str(exc)

    def metadata(key):
        if key not in meta:
            raise Unknown(error)
        return field(meta[key])

    def branch():
        name = metadata("default_branch")
        if name in (".", ".."):
            raise Unknown("브랜치 이름 오류")
        return quote(name, safe="")

    def gh(title, read, advice):
        row("GitHub REST", title, read, advice)

    gh("공개 범위", lambda: metadata("visibility"), "공개 범위에 따라 접근 대상이 달라집니다. 의도한 범위인지 확인하세요.")
    gh("협업자", lambda: collaborators(fetch), "관리 및 쓰기 권한으로 설정이나 코드를 바꿀 수 있습니다. 역할별 인원을 검토하세요.")
    gh("기본 브랜치", lambda: metadata("default_branch"), "아래 보호 설정의 대상입니다. 실제 병합 대상과 비교하세요.")
    gh("규칙 세트 적용 규칙", lambda: ruleset(fetch, branch()), "규칙 유형과 필수 상태 검사 이름을 CI 및 리뷰 정책과 비교하세요.")
    gh("브랜치 보호", lambda: protection(fetch, branch()), "기존 브랜치 보호와 별도로 규칙 세트도 리뷰를 요구할 수 있습니다. 규칙 세트와 함께 우회 권한을 확인하세요.")
    gh("상호작용 제한", lambda: interactions(fetch), "GitHub의 참여 제한은 만료될 수 있습니다. ADE 명령 권한도 확인하세요.")
    gh("Actions 기본 토큰", lambda: workflow(fetch), "워크플로에서 권한을 바꿀 수 있습니다. 쓰기 권한이 필요한 작업을 확인하세요.")
    gh("포크 실행 승인", lambda: field(fetch("/actions/permissions/fork-pr-contributor-approval")["approval_policy"]),
       "외부 코드 실행 범위를 결정합니다. 승인 대상과 워크플로를 함께 확인하세요.")

    project = read_project()

    def policy():
        if not project or len(project.split()) != 7:
            raise Unknown("실행 서버와 Compose DB의 일치 여부 또는 프로젝트 확인 필요")
        repo_id, state, flow, mode, goal, scope, halted = project.split()
        if str(meta.get("id")) != repo_id:
            raise Unknown("GitHub 저장소 ID 대조 불가")
        if state not in ("READY", "PAUSED"):
            raise Unknown("프로젝트 상태 " + field(state))
        if flow not in ("OFF", "TRIAGE", "AUTO") or mode not in ("OFF", "REVIEW", "MERGE"):
            raise Unknown("지원하지 않는 설정")
        if halted not in ("0", "1") or goal not in ("0", "1") or scope not in ("DOCUMENTS", "SMALL_CHANGES"):
            raise Unknown("병합 범위 미확인")
        return state, flow, mode, goal, scope, halted

    def ade(title, read, advice):
        def saved_value():
            state, *args = policy()
            prefix = "PAUSED · 일시 중지 · 저장된 설정 " if state == "PAUSED" else ""
            return prefix + read(*args)

        row("ADE Compose DB", title, saved_value, advice)

    ade("이슈 분류", lambda f, m, g, s, h: f + " · " + flag(f != "OFF"),
        "외부 이슈도 분류 자원을 씁니다. 분류 상한을 확인하세요.")
    ade("구현 요청", lambda f, m, g, s, h: {"OFF": "라벨 요청 꺼짐", "TRIAGE": "쓰기 권한자의 ade 라벨",
        "AUTO": "쓰기 권한자의 ade 라벨과 조건을 충족한 작은 이슈 자동 시작"}[f],
        "일반 댓글은 실행 명령이 아닙니다. 앱의 일반 /ade 작업 명령은 신뢰 관계와 운영자 ID를 확인합니다. 질문 답변 권한은 별도입니다.")

    def outside_review(flow, mode, goal, scope, halted):
        outside = "REVIEW" if mode == "MERGE" and goal == "1" else mode
        return outside + " · " + flag(outside != "OFF")

    def merge(flow, mode, goal, scope, halted):
        if halted == "1":
            return "중단됨 · 프로젝트에서 중단 사유를 확인하세요."
        if mode != "MERGE":
            return "꺼짐"
        return ("목표만" if goal == "1" else "켜짐") + " · " + scope

    ade("외부 PR 리뷰", outside_review,
        "같은 저장소의 PR을 대상으로 합니다. 포크의 Actions 정책은 별도로 확인하세요.")
    ade("자동 병합", merge,
        "ADE 설정만으로 GitHub 직접 병합을 제한할 수 없습니다. 기본 브랜치 보호를 확인하세요.")


def main(args):
    if os.geteuid() != 0:
        raise SystemExit("서버 관리자만 실행할 수 있습니다.")
    if (len(args) not in (1, 2) or args[1:] not in ([], ["--token"])
            or not re.fullmatch(r"[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+", args[0])
            or args[0].split("/")[1] in (".", "..")):
        raise SystemExit("사용법은 sudo ade security audit owner/repo [--token] 입니다.")
    repo = args[0]
    token = ""
    if len(args) == 2:
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            try:
                token = getpass.getpass("GitHub 읽기 토큰을 입력하세요. ")
            except (getpass.GetPassWarning, EOFError, OSError):
                raise SystemExit("숨김 입력이 가능한 터미널이 필요합니다.") from None
        if not re.fullmatch(r"[a-zA-Z0-9_-]+", token):
            raise SystemExit("토큰 형식을 확인하세요.")
    print("보안 진단 · " + repo)
    report(github(repo, token), lambda: verified_settings(repo))


if __name__ == "__main__":
    main(sys.argv[1:])
