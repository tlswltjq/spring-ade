# tests/의 테스트를 모두 실행한다. 하나라도 틀리면 1로 끝난다.
failed=0

# 쓰는 법: expect <나와야 하는 값> <script> <인자...>
expect() {
    local expected="$1" actual
    shift
    actual="$(bash "$@")"
    if [ "$actual" = "$expected" ]; then
        echo "통과: $* -> $actual"
    else
        echo "실패: $* -> $actual, $expected 이어야 한다"
        failed=1
    fi
}

for file in tests/*.sh; do
    . "$file"
done
exit $failed
