#!/bin/sh
set -eu

if [ "${CRAWLER_STACK_CONFIG:-0}" = "1" ]; then
    java -Dfile.encoding=UTF-8 -cp out release.Configure
fi

if [ "$#" -eq 0 ]; then
    set -- 8080 8081
fi

exec java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 \
    -Duser.timezone=Asia/Shanghai -cp out App "$@"
