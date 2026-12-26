# CI가 실행한다. 테스트에 더해 한 줄이 80자를 넘지 않는지 본다.
bash test.sh || exit 1
if LC_ALL=C.UTF-8 grep -nE '^.{81,}$' *.sh tests/*.sh; then
    echo "실패: 위의 줄이 80자를 넘는다"
    exit 1
fi
echo "모두 통과했다"
