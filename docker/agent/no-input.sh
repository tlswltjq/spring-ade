# claude가 명령마다 새로 띄우는 bash가 명령보다 먼저 읽는다(BASH_ENV). 입력을 줄 사람이 없는데 열어 두면, 입력을 읽는 명령이 상한까지 멈춰 있다.
# claude는 heredoc이 든 명령에는 입력을 닫아 주지 않는다. 따옴표를 잘못 적어 cat만 남아도 바로 끝나게 한다.
# CLAUDECODE는 claude가 띄운 명령에만 있다. claude를 감싼 script는 지시문을 입력으로 받으므로 닫지 않는다.
# 이 명령이 띄우는 script에는 넘기지 않는다. 앞의 명령이 pipe로 준 입력을 읽어야 한다.
if [ -n "${CLAUDECODE:-}" ]; then
    unset BASH_ENV
    exec < /dev/null
fi
