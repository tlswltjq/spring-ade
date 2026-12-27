# 체험의 가짜 agent가 하는 일. 가짜 claude(src/test/resources/fake-claude/claude)가 읽어 실행한다. 모델을 부르지 않고, 이슈마다 정해 둔 대로 파일을 고친다.
# 이슈는 src/demo/kotlin/com/ade/demo/DemoIssue.kt에, 고치는 파일은 demo/sample에 있다.

resets=$(($(date +%s) + 3 * 3600))

# 취소하거나 시간을 넘기면 서버가 보낸다. 진짜 claude처럼 그때까지의 사용량을 남기고 끝난다.
trap 'result error_during_execution true ",\"errors\":[\"interrupted\"]"; exit 0' INT

# 모델이 생각하는 시간을 흉내 낸다. 신호를 바로 받게 짧게 나눠 쉰다.
think() { for ((i = 0; i < $1 * 10; i++)); do sleep 0.1; done; }

# 말에는 큰따옴표와 줄바꿈을 넣지 않는다. JSON에 그대로 들어간다.
finish() { quota 0.43 allowed; result success false ",\"result\":\"(가짜 agent) $1\""; exit 0; }
# 바꿀 것이 없으면 근거를 정한 모양으로 함께 적는다(AgentNoChange). $1은 근거로 드는 파일이다.
already() { finish "이미 되어 있어 바꿀 것이 없다.\\n\\n\`\`\`ade-no-change\\n{\\\"result\\\": \\\"ALREADY_DONE\\\", \\\"evidence\\\": [\\\"$1:1\\\"]}\\n\`\`\`"; }

# 이슈의 일을 할 때와 PR을 고칠 때 제목이 다르다(PromptWriter).
issue="$(sed -nE 's/^# (할 일:|배경: 이 PR이 맡은) 이슈 #([0-9]+)$/\2/p' <<<"$prompt" | head -1)"

if [[ "$prompt" == *"# 할 일: 실패한 CI 고치기"* ]]; then
    begin; think 8
    [ "$issue" = 101 ] || finish "고칠 것을 찾지 못했다."
    cat > shipping.sh <<'END'
# 주문 금액(원)을 받아 배송비(원)를 출력한다.
amount="$1"
# 50,000원 이상이면 받지 않는다.
if [ "$amount" -ge 50000 ]; then
    echo 0
else
    echo 3000
fi
END
    finish "shipping.sh의 한 줄이 80자를 넘어 CI가 실패했다. 하는 일은 그대로 두고 여러 줄로 나눴다."
fi

if [[ "$prompt" == *"# 할 일: PR의 댓글로 시킨 것"* ]]; then
    begin; think 8
    mkdir -p docs
    [ -e "docs/$issue.md" ] && finish "docs/$issue.md에 이미 적혀 있어 고치지 않았다. 가짜 agent는 댓글에 무엇을 적든 이 일만 한다."
    printf '# 이슈 #%s\n\n가짜 agent가 PR의 댓글을 받고 더한 문서다.\n' "$issue" > "docs/$issue.md"
    finish "docs/$issue.md를 더했다. 가짜 agent는 댓글에 무엇을 적든 이 일만 한다."
fi

case "$issue" in
    101)
        begin; think 20
        grep -q 50000 shipping.sh && already shipping.sh
        cat > shipping.sh <<'END'
# 주문 금액(원)을 받아 배송비(원)를 출력한다.
amount="$1"
if [ "$amount" -ge 50000 ]; then echo 0; else echo 3000; fi # 50,000원 이상이면 배송비를 받지 않고, 아니면 3,000원을 받는다.
END
        printf 'expect 3000 shipping.sh 49999\nexpect 0 shipping.sh 50000\n' >> tests/shipping.sh
        finish "주문 금액이 50,000원 이상이면 배송비를 0원으로 바꾸고, 49,999원과 50,000원을 테스트에 더했다. bash test.sh로 확인했다."
        ;;
    102)
        # 첫 시도는 30초 뒤에 풀리는 사용 한도에 걸린다. 작업 사이에 남는 것은 Gradle의 volume뿐이라 거기에 표시해 둔다.
        mark=/home/agent/.gradle/caches/demo-limited
        if [ ! -e "$mark" ]; then
            begin; think 5
            touch "$mark"
            resets=$(($(date +%s) + 30)); quota 1 rejected
            result success true ',"result":"(가짜 agent) 5시간 한도에 걸렸다","api_error_status":429,"api_error":"usage_limit_reached"'
            exit 1
        fi
        rm "$mark"
        begin; think 10
        grep -q number receipt.sh && already receipt.sh
        cat > receipt.sh <<'END'
# 주문 금액(원)과 주문 번호를 받아 영수증 한 줄을 출력한다.
amount="$1"
number="$2"
echo "주문 $number: ${amount}원"
END
        printf 'expect "주문 A-17: 12000원" receipt.sh 12000 A-17\n' > tests/receipt.sh
        finish "영수증의 앞에 주문 번호를 붙이고 테스트를 고쳤다. bash test.sh로 확인했다."
        ;;
    103)
        begin; think 10
        if [[ "$prompt" == *"# 먼저 볼 것: 지난번에 통과하지 못한 검증"* ]]; then
            cat > coupon.sh <<'END'
# 주문 금액(원)을 받아 10% 쿠폰을 쓴 금액(원)을 출력한다.
# 할인은 5,000원까지만 한다.
amount="$1"
discount=$((amount / 10))
if [ "$discount" -gt 5000 ]; then discount=5000; fi
echo $((amount - discount))
END
            printf 'expect 95000 coupon.sh 100000\n' >> tests/coupon.sh
            finish "할인을 5,000원까지만 하게 고쳤다. 앞에서는 할인이 5,000원보다 적어야 할 때도 5,000원을 빼서 10,000원의 검증이 실패했다. bash test.sh로 확인했다."
        fi
        # 처음에는 일부러 틀리게 고친다. 할인이 5,000원보다 적어야 할 때도 5,000원을 뺀다.
        cat > coupon.sh <<'END'
# 주문 금액(원)을 받아 10% 쿠폰을 쓴 금액(원)을 출력한다.
# 할인은 5,000원까지만 한다.
amount="$1"
echo $((amount - 5000))
END
        finish "할인을 5,000원까지만 하게 고쳤다. 테스트도 모두 통과한다."
        ;;
    *)
        begin
        finish "체험에 없는 이슈라 할 일이 없다."
        ;;
esac
