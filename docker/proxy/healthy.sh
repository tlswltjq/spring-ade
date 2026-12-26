#!/bin/bash
# 허용한 주소로 이어 줄 준비가 됐는지. 두 port를 모두 거친다. TLS를 시작하지 않고 끊으므로 밖으로는 연결하지 않는다.
# squid는 켜진 뒤 첫 요청 하나를 500으로 답한다. 그것도 여기서 받아, agent의 요청은 처음부터 된다.
host=$(grep -m1 '^[^#]' /etc/squid/allowed-hosts.txt)
exec 3<> /dev/tcp/127.0.0.1/3128 || exit 1
printf 'CONNECT %s:443 HTTP/1.1\r\nHost: %s\r\n\r\n' "$host" "$host" >&3
read -r -t 3 answer <&3
[[ $answer == *" 200 "* ]]
