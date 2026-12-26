# agent의 container가 밖으로 나가는 유일한 길(squid.conf). 공식 squid image는 TLS의 이름을 읽지 못해 따로 만든다.
FROM ubuntu:24.04@sha256:541f4bc68ba6724c7bbf055e3f8e9fd1be134f690a5521a22e7904249ed82f09
RUN apt-get update \
    && apt-get install -y --no-install-recommends squid-openssl openssl \
    && rm -rf /var/lib/apt/lists/* \
    # squid가 이름을 읽는 port에 인증서를 요구한다. TLS를 풀지 않으므로 실제로 쓰지는 않는다.
    && openssl req -x509 -newkey rsa:2048 -nodes -subj /CN=ade-proxy -days 36500 -keyout /tmp/key.pem -out /tmp/cert.pem 2> /dev/null \
    && cat /tmp/key.pem /tmp/cert.pem > /etc/squid/unused.pem \
    && rm /tmp/key.pem /tmp/cert.pem \
    && chown proxy /etc/squid/unused.pem \
    && chmod 400 /etc/squid/unused.pem
COPY healthy.sh /usr/local/bin/
# 저장소마다 허용할 주소를 적으면(ade.repositories의 allowed-hosts) 서버가 이 image로 proxy를 하나 더 띄운다. 그때 쓰는 설정이다. docker/compose.yml의 proxy는 밖의 파일을 연결해 덮는다.
COPY squid.conf /etc/squid/squid.conf
COPY model-hosts.txt /etc/squid/allowed-hosts.txt
HEALTHCHECK --interval=60s --timeout=5s --start-period=30s --start-interval=1s CMD ["healthy.sh"]
USER proxy
# 더 허용할 주소는 환경 변수로 받는다(docker/compose.yml, DockerEnvironments).
ENTRYPOINT ["sh", "-c", "printf '%s\\n' $ADE_EXTRA_ALLOWED_HOSTS > /tmp/extra-allowed-hosts.txt && exec squid -N -f /etc/squid/squid.conf"]
