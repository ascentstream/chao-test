#!/bin/sh

#===========================================================================================
# Java Environment Setting
#===========================================================================================
error_exit ()
{
    echo "ERROR: $1 !!"
    exit 1
}

[ ! -e "$JAVA_HOME/bin/java" ] && JAVA_HOME=$HOME/jdk/java
[ ! -e "$JAVA_HOME/bin/java" ] && JAVA_HOME=/usr/java
[ ! -e "$JAVA_HOME/bin/java" ] && error_exit "Please set the JAVA_HOME variable in your environment, We need java(x64)!"

export JAVA_HOME
export JAVA="$JAVA_HOME/bin/java"
export BASE_DIR=$(dirname $0)/..
export CLASSPATH=.:${BASE_DIR}/conf:${CLASSPATH}
echo $CLASSPATH
#===========================================================================================
# JVM Configuration
#===========================================================================================
# G1: the image runs Java 17 (Dockerfile), where the CMS collector these lines
# used to request no longer exists; the extension mechanism that loaded the jars
# from lib/ (-Djava.ext.dirs) was removed in Java 9, so lib/ is on the classpath.
JAVA_OPT="${JAVA_OPT} -server -Xms256m -Xmx256m "
JAVA_OPT="${JAVA_OPT} -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:SoftRefLRUPolicyMSPerMB=0 -XX:+DisableExplicitGC"
JAVA_OPT="${JAVA_OPT} -XX:-OmitStackTraceInFastThrow"
JAVA_OPT="${JAVA_OPT} -XX:-UseLargePages"
JAVA_OPT="${JAVA_OPT} -Dlog4j.configurationFile=../conf/log4j2.xml"
JAVA_OPT="${JAVA_OPT} -cp ${CLASSPATH}:${BASE_DIR}/lib/*"
$JAVA ${JAVA_OPT} $@
