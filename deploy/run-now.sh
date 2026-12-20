#!/usr/bin/env bash
# 정해진 시간을 기다리지 않고 대기열을 지금 한 번 처리한다 (처리 후 종료).
# 서비스로 떠 있는 ragbatch 와 같이 돌아도 된다: 요청은 한쪽만 가져간다.
set -euo pipefail
APP_DIR="$HOME/.local/ragbatch"
cd "$APP_DIR"
exec "$(/usr/libexec/java_home -v 21)/bin/java" -Xmx256m -jar app.jar --ragbatch.run-once=true
