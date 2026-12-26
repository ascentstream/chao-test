# Java 17: the build compiles with --release 17 (pom.xml), and the CI's JDK is
# 17 - the runtime image has to match, or Java 9+ APIs compile fine and blow up
# with NoSuchMethodError inside the pod (seen 2026-12-22: Map.of on a JRE 8).
FROM amazoncorretto:17
WORKDIR /app
ADD ./target/chao-test-1.0-SNAPSHOT-bin.tar.gz /app
RUN  #tail -f chao-test-1.0-SNAPSHOT/bin/runserver.sh
