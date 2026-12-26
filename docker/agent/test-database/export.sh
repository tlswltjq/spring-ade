#!/bin/bash
# 공식 MySQL image에서 agent의 image로 옮길 것을 /opt/mysql에 모은다. Dockerfile의 mysql 단계에서 한 번 실행한다.
# 공식 image의 함수를 그대로 쓴다. source하면 함수만 읽고 실행하지는 않는다. 정하지 않은 변수를 읽으므로 -u는 켜지 않는다.
set -eo pipefail
source /usr/local/bin/docker-entrypoint.sh

if [[ $(id -u) = 0 ]]; then
    # agent의 image와 배포판이 달라 library도 함께 옮긴다. 이름이 CPU마다 다른 loader는 ld.so로 부른다.
    mkdir -p /opt/mysql/lib /opt/mysql/usr/sbin /opt/mysql/usr/lib64 /opt/mysql/usr/share
    cp /usr/sbin/mysqld /opt/mysql/usr/sbin/
    cp -r /usr/lib64/mysql /opt/mysql/usr/lib64/
    cp -r /usr/share/mysql-8.4 /opt/mysql/usr/share/
    ldd /usr/sbin/mysqld | grep -o ' /lib64/[^ ]*' | xargs -I{} cp -L {} /opt/mysql/lib/
    cp -L "$(ldd /usr/sbin/mysqld | grep -o '^[[:space:]]*/lib[^ ]*/ld-linux[^ ]*' | tr -d '[:space:]')" /opt/mysql/lib/ld.so
    echo "$MYSQL_VERSION" | grep -oE '^[0-9]+\.[0-9]+\.[0-9]+' > /opt/mysql/version

    gosu mysql "$0"

    # 새 DB는 이것을 복사해서 시작한다. 서버의 번호는 저마다 새로 만들게 지운다.
    rm -f /var/lib/mysql/auto.cnf
    cp -r /var/lib/mysql /opt/mysql/data
    # agent의 container는 어떤 사용자 번호로든 돈다.
    chmod -R a+rX /opt/mysql
    exit
fi

# 처음 띄운 공식 container가 하는 준비. 시간대의 이름도 들어간다. root의 비밀번호는 띄울 때 바꾼다(TestDatabases.java).
export MYSQL_ALLOW_EMPTY_PASSWORD=yes
docker_setup_env mysqld
docker_init_database_dir mysqld
docker_temp_server_start mysqld
docker_setup_db
docker_temp_server_stop
