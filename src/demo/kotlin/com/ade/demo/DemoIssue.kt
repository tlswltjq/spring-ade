package com.ade.demo

// 예시 저장소(demo/sample)의 이슈. 가짜 agent가 이슈마다 무엇을 하는지는 demo/agent/work.sh에 있다.
enum class DemoIssue(
    val number: Int,
    val title: String,
    // 화면에 적어 줄, 이 이슈로 볼 수 있는 것. agent에는 넘어가지 않는다.
    val shows: String,
    val body: String,
) {
    SHIPPING(
        101,
        "5만 원 이상 주문하면 배송비를 받지 않는다",
        "PR을 열고, 실패한 CI를 스스로 고치고, PR에 댓글로 시킨 것을 한다. agent가 일하는 동안 서버를 껐다 켜 볼 수 있다.",
        """
        지금은 주문 금액과 상관없이 배송비가 3,000원이다(`shipping.sh`).

        - 주문 금액이 50,000원 이상이면 배송비는 0원이다.
        - 딱 50,000원인 경우도 테스트한다(`tests/shipping.sh`).
        """.trimIndent(),
    ),
    RECEIPT(
        102,
        "영수증에 주문 번호를 넣는다",
        "agent가 구독의 사용 한도에 걸린다. 서버가 30초 뒤의 초기화까지 기다렸다가 새 시도로 이어 간다.",
        """
        영수증(`receipt.sh`)에 금액만 있어 어느 주문인지 알 수 없다. 둘째 인자로 주문 번호를 받아 앞에 붙인다.

        예: `bash receipt.sh 12000 A-17`은 `주문 A-17: 12000원`이다.
        """.trimIndent(),
    ),
    COUPON(
        103,
        "쿠폰 할인은 5,000원까지만 한다",
        "agent가 틀리게 고치고도 다 했다고 말한다. 서버가 테스트를 직접 돌려 알아채고, 실패한 내용을 알려 주어 이어서 고친 뒤에 PR을 연다.",
        """
        10% 쿠폰(`coupon.sh`)의 할인에 상한이 없다. 할인은 5,000원까지만 한다. 그보다 적은 할인은 지금과 같다.
        """.trimIndent(),
    ),
}
