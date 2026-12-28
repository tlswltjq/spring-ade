#!/usr/bin/env bash
# CI가 통과한 main의 commit 하나로 태그와 GitHub Release를 만든다. .github/workflows/release.yml이 부른다.
#   deploy/release.sh <commit>
# 서버는 sudo ade update로 최신 release를 받는다(install.sh). 태그는 옮기지 않고 매번 새로 만든다.
set -euo pipefail

fail() { printf '%s\n' "$*" >&2; exit 1; }

# release의 태그를 새것부터 출력한다.
versions() { git tag --list 'v*' --sort=-version:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' || true; }

# 앞자리는 build.gradle.kts의 version을 따르고, 끝자리는 그 앞자리의 마지막 release보다 하나 크다.
next_version() {
    local base last
    base=$(git show "$1:build.gradle.kts" | sed -nE 's/^version = "([0-9]+\.[0-9]+)"$/\1/p')
    [[ -n $base ]] || fail 'build.gradle.kts의 version이 "0.1"처럼 두 자리가 아닙니다.'
    last=$(versions | grep -F "v$base." | head -n 1 || true)
    if [[ -n $last ]]; then echo "v$base.$(( ${last##*.} + 1 ))"; else echo "v$base.0"; fi
}

# 앞의 release 뒤에 main에 들어온 것을 한 줄씩 적는다. PR을 merge commit으로 병합했으면 제목이 본문의 첫 줄에 있다.
changes() {
    local commit subject title
    for commit in $(git rev-list --first-parent "$1"); do
        subject=$(git log -1 --format=%s "$commit")
        if [[ $subject =~ ^Merge\ pull\ request\ (#[0-9]+)\  ]]; then
            title=$(git log -1 --format=%b "$commit" | sed -n 1p)
            subject="${title:-$subject} (${BASH_REMATCH[1]})"
        fi
        printf -- '- %s\n' "$subject"
    done
}

main() {
    local commit latest version notes
    commit=$(git rev-parse --verify "${1:?commit을 적습니다}^{commit}")
    latest=$(versions | head -n 1)
    # 옛 commit의 CI를 다시 돌린 것이다. 최신 release가 옛 버전이 되면 안 된다.
    if [[ -n $latest ]] && git merge-base --is-ancestor "$commit" "$latest"; then
        echo "이미 $latest 에 들어 있어 release를 만들지 않습니다."
        return
    fi
    version=$(next_version "$commit")
    [[ $(printf '%s\n' "$latest" "$version" | sort -V | tail -n 1) == "$version" ]] \
        || fail "$version 은 마지막 release인 $latest 보다 낮습니다. build.gradle.kts의 version을 봅니다."
    if [[ -n $latest ]]; then
        notes=$(changes "$latest..$commit")
    else
        notes="첫 release입니다. 앞으로 main에 병합한 것이 CI를 통과할 때마다 하나씩 만듭니다."
    fi
    # GitHub가 받는 길이는 125,000자다.
    notes=${notes:0:100000}
    # 태그도 GitHub가 함께 만든다. 하나만 생기고 멈추지 않는다.
    # 그사이 main에서 workflow 파일이 바뀌었으면 GitHub가 거절한다. 그 변경의 CI가 통과할 때 만드는 release에 이 commit도 들어간다.
    gh release create "$version" --target "$commit" --title "$version" --notes-file - --latest <<< "$notes"
    echo "$version 을 만들었습니다: $commit"
}

main "$@"
