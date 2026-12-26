#!/bin/sh
# container의 명령 옆에 테스트용 DB를 띄우는 서버(TestDatabases.java)를 켠다. 명령이 끝나면 container와 함께 사라진다.
# 따로 만든 image가 JAVA_HOME을 바꿔도 이 image의 JDK로 켠다.
# 저장소마다 설치한 언어의 PATH 같은 것(setup/run.sh).
[ ! -f /opt/setup/environment ] || . /opt/setup/environment
# 받은 라이브러리만 다음 작업에 남긴다. mvn install이나 publishToMavenLocal로 넣은 것이 남으면, 병합되지 않은 코드로 다른 작업을 검증한다. 넣은 것의 폴더에만 이 파일이 있다.
[ ! -d "$HOME/.downloads/maven/repository" ] || find "$HOME/.downloads/maven/repository" -name maven-metadata-local.xml -printf '%h\0' | xargs -0r rm -rf
# 명령의 하위 process가 되지 않게 한 번 더 나눈다. 명령에 넘긴 인증 정보는 넘기지 않는다.
(env -i LANG=C.UTF-8 "PATH=$PATH" /opt/java/openjdk/bin/java -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx64m \
    -cp /opt/test-database TestDatabases < /dev/null > /tmp/ade-test-databases.log 2>&1 &)
exec "$@"
