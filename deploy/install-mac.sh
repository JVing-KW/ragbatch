#!/usr/bin/env bash
# Mac 에 ragbatch 와 Ollama(bge-m3)를 로그인할 때마다 자동으로 켜지는 서비스(launchd)로 설치한다.
#
#   deploy/install-mac.sh            빌드 → ~/.local/ragbatch 에 설치 → 서비스 (다시) 시작
#   deploy/install-mac.sh --uninstall  서비스 끄고 등록 해제 (설치 폴더와 모델은 남김)
#
# 필요: ~/.local/bin/ollama (Ollama v0.5.7, macOS 13 에서 쓸 수 있는 마지막 공식 빌드 계열), Java 21, 이 폴더의 .env
set -euo pipefail
cd "$(dirname "$0")/.."

APP_DIR="$HOME/.local/ragbatch"
AGENTS="$HOME/Library/LaunchAgents"
LOGS="$HOME/Library/Logs"
OLLAMA_BIN="$HOME/.local/bin/ollama"
JAVA_BIN="$(/usr/libexec/java_home -v 21)/bin/java"
UID_NUM="$(id -u)"

unload() {
  for name in com.ragtest.ragbatch com.ragtest.ollama; do
    launchctl bootout "gui/$UID_NUM/$name" 2>/dev/null || true
    # bootout 은 바로 돌아오지만 서비스가 내려가는 데 시간이 걸린다. 다 내려가기 전에 bootstrap 하면 "5: Input/output error"
    for _ in $(seq 1 30); do
      launchctl print "gui/$UID_NUM/$name" >/dev/null 2>&1 || break
      sleep 1
    done
  done
}

if [ "${1:-}" = "--uninstall" ]; then
  unload
  rm -f "$AGENTS/com.ragtest.ragbatch.plist" "$AGENTS/com.ragtest.ollama.plist"
  echo "==> 서비스 해제 완료 (남은 것: $APP_DIR, ~/.ollama 모델, $OLLAMA_BIN)"
  exit 0
fi

[ -f .env ] || { echo ".env 가 없습니다 (.env.example 참고)"; exit 1; }
[ -x "$OLLAMA_BIN" ] || { echo "$OLLAMA_BIN 이 없습니다"; exit 1; }

echo "==> 빌드"
./gradlew -q clean bootJar
mkdir -p "$APP_DIR" "$AGENTS" "$LOGS"
cp build/libs/ragbatch-*.jar "$APP_DIR/app.jar"
cp .env "$APP_DIR/.env" && chmod 600 "$APP_DIR/.env"

echo "==> launchd 서비스 등록"
cat > "$AGENTS/com.ragtest.ollama.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>com.ragtest.ollama</string>
  <key>ProgramArguments</key><array><string>$OLLAMA_BIN</string><string>serve</string></array>
  <key>EnvironmentVariables</key><dict><key>OLLAMA_HOST</key><string>127.0.0.1:11434</string></dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$LOGS/ollama.log</string>
  <key>StandardErrorPath</key><string>$LOGS/ollama.log</string>
</dict></plist>
PLIST
cat > "$AGENTS/com.ragtest.ragbatch.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>com.ragtest.ragbatch</string>
  <key>ProgramArguments</key><array>
    <string>$JAVA_BIN</string><string>-Xms64m</string><string>-Xmx256m</string><string>-jar</string><string>$APP_DIR/app.jar</string>
  </array>
  <key>WorkingDirectory</key><string>$APP_DIR</string>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ThrottleInterval</key><integer>30</integer>
  <key>StandardOutPath</key><string>$LOGS/ragbatch.log</string>
  <key>StandardErrorPath</key><string>$LOGS/ragbatch.log</string>
</dict></plist>
PLIST

unload
launchctl bootstrap "gui/$UID_NUM" "$AGENTS/com.ragtest.ollama.plist"
launchctl bootstrap "gui/$UID_NUM" "$AGENTS/com.ragtest.ragbatch.plist"
echo "==> 완료. 로그: $LOGS/ragbatch.log, $LOGS/ollama.log"
