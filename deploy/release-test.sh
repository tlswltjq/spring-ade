#!/usr/bin/env bash
# release.sh를 임시 저장소와 가짜 gh로 확인한다. GitHub를 부르지 않는다.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
TEMP=$(mktemp -d)
trap 'rm -rf "$TEMP"' EXIT
fail() { printf '실패: %s\n' "$*" >&2; exit 1; }

export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.com GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.com
mkdir "$TEMP/bin" "$TEMP/repo"
# 부른 그대로 적고, GitHub처럼 태그를 만든다.
cat > "$TEMP/bin/gh" <<'GH'
#!/usr/bin/env bash
printf '%s\n' "$*" > "$CALLED"
cat > "$CALLED.notes"
git tag "$3" "$5"
GH
chmod +x "$TEMP/bin/gh"
export PATH=$TEMP/bin:$PATH CALLED=$TEMP/called
cd "$TEMP/repo"
git init -q -b main

commit() { git commit -q --allow-empty -m "$@"; }
version() { sed "s/^version = .*/version = \"$1\"/" "$HERE/../build.gradle.kts" > build.gradle.kts; git add build.gradle.kts; }
release() { rm -f "$CALLED"*; bash "$HERE/release.sh" "${1:-HEAD}" > "$TEMP/output" 2>&1; }
# 만든 버전과 변경 내용을 본다.
made() {
    [[ -f $CALLED && $(< "$CALLED") == "release create $1 --target $(git rev-parse HEAD) --title $1 --notes-file - --latest" ]] || fail "$1 을 만들지 않았다: $(cat "$CALLED" "$TEMP/output" 2>&1)"
    [[ $(< "$CALLED.notes") == "$2" ]] || fail "$1 의 변경 내용이 다르다: $(< "$CALLED.notes")"
}

# 저장소에 적힌 version을 그대로 읽을 수 있다.
cp "$HERE/../build.gradle.kts" . && git add build.gradle.kts
commit "처음 (#1)"
release || fail "지금의 build.gradle.kts로 만들지 못했다: $(< "$TEMP/output")"
git tag | xargs git tag -d > /dev/null

version 0.1
commit "앞자리를 정한다"
first=$(git rev-parse HEAD)
release
made v0.1.0 "첫 release입니다. 앞으로 main에 병합한 것이 CI를 통과할 때마다 하나씩 만듭니다."

# CI가 취소된 commit이 있으면 다음 release가 함께 담는다. merge commit으로 병합한 PR은 그 안의 commit이 아니라 PR의 제목을 적는다.
# shellcheck disable=SC2016 # 풀리지 않아야 하는 제목이다.
commit '한 commit으로 병합 $(touch 하지않는다) `id` (#2)'
git checkout -q -b feature
commit "작업 하나"
commit "작업 둘"
git checkout -q main
git merge -q --no-ff feature -m "Merge pull request #3 from owner/feature" -m "merge commit으로 병합"
release
# shellcheck disable=SC2016
made v0.1.1 '- merge commit으로 병합 (#3)
- 한 commit으로 병합 $(touch 하지않는다) `id` (#2)'
[[ ! -e 하지않는다 ]] || fail "제목을 명령으로 실행했다"

# 같은 commit이나 옛 commit의 CI를 다시 돌려도 만들지 않는다.
for old in HEAD "$first"; do
    release "$old" || fail "이미 release한 commit에서 실패했다"
    [[ ! -f $CALLED ]] || fail "이미 release한 commit으로 또 만들었다"
done

# 끝자리는 글자가 아니라 숫자로 센다. release의 모양이 아닌 태그는 보지 않는다.
git tag v0.1.9 HEAD
git tag v0.1.99-rc1 HEAD
git tag v9 HEAD
commit "열 번째 (#4)"
release
made v0.1.10 "- 열 번째 (#4)"
commit "열 다음 (#8)"
release
made v0.1.11 "- 열 다음 (#8)"

# 앞자리를 올리면 0부터 다시 센다. 내리면 서버의 최신이 옛 버전이 되므로 실패한다.
version 0.2
commit "크게 바뀌었다 (#5)"
release
made v0.2.0 "- 크게 바뀌었다 (#5)"
version 0.1
commit "잘못 내렸다 (#6)"
! release || fail "앞의 release보다 낮은 버전을 만들었다"
version 0.2.1
commit "모양이 다르다 (#7)"
! release || fail "version의 모양이 다른데 만들었다"
[[ ! -f $CALLED ]] || fail "실패했는데 release를 만들었다"
echo "모두 확인했다."
