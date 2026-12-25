#!/bin/bash
# 아반떼 게이지 APK 빌드 (맥). Gradle 없이 SDK 도구만 씀.
# 사용: ./build.sh           → build/avante-gauge.apk
#       ./build.sh install   → 빌드 후 adb로 폰에 설치
#       ./build.sh release   → 빌드 후 GitHub Releases에 올림 (폰이 인터넷 잡히면 자동 업데이트)
#       ./build.sh logs      → 폰 'CAN' 탭에서 기록한 CSV를 logs/ 로 가져옴
#       ./build.sh beta-old  → 최신 릴리스만 남기고 이전 앱 릴리스를 beta(프리릴리스)로 표시
#       ./build.sh fw-flash  → 동글 펌웨어 빌드 후 USB로 올림
#       ./build.sh fw-release → 동글 펌웨어 빌드 후 GitHub에 올림 (동글이 Wi-Fi 잡히면 자동 업데이트)
#       ./build.sh roads-release → 도로망 지도(maps/)를 GitHub에 올림 (폰이 인터넷 잡히면 받음)
set -e
cd "$(dirname "$0")"

: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
: "${SDK:=/opt/homebrew/share/android-commandlinetools}"
: "${BT:=$SDK/build-tools/34.0.0}"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"   # apksigner 등이 PATH의 java를 씀

# 소스를 GitHub에 커밋·푸시 (잔디 + 변경 기록). 폴더가 git 저장소일 때만, 아니면 건너뜀
git_save() {
  [ -d .git ] || return 0
  git add -A
  if git diff --cached --quiet; then echo "(커밋할 변경 없음)"; else git commit -q -m "$1"; fi
  git push -q origin main || { echo "푸시 실패: 인터넷 또는 'gh auth setup-git' 확인"; return 1; }
  echo "커밋·푸시: $1"
}

# 버전: VERSION 파일 (주.기능.패치, 예: 1.2.1). 테스트 빌드는 "1.2.1-dev"
#   ./build.sh release feat "msg"  → 계기판 기능 추가: 1.2.1 → 1.3.0
#   ./build.sh release fix  "msg"  → 버그 수정·편의성: 1.2.1 → 1.2.2
#   첫 수는 VERSION 파일을 직접 고침
APPVER=$(tr -d ' \n' < VERSION 2>/dev/null || echo 1.0.0)
case "$APPVER" in *.*.*) ;; *.*) APPVER="$APPVER.0";; esac
IFS=. read -r V_MAJ V_MIN V_PAT <<< "$APPVER"

# 릴리스 메모: ./build.sh release fix "기어 표시 안정화" / ./build.sh fw-release "..."  (안 쓰면 물어봄)
KIND=""
if [ "$1" = "release" ]; then
  case "$2" in feat|fix) KIND="$2"; MSG="$3";; *) MSG="$2";; esac
  while [ "$KIND" != "feat" ] && [ "$KIND" != "fix" ]; do
    [ -t 0 ] || { echo "release 종류가 필요해요: ./build.sh release feat|fix \"메모\""; exit 1; }
    read -r -p "종류 (feat = 계기판 기능 추가 / fix = 버그·편의성): " KIND
  done
else
  MSG="$2"
fi
if { [ "$1" = "release" ] || [ "$1" = "fw-release" ]; } && [ -z "$MSG" ] && [ -t 0 ]; then
  read -r -p "변경 내용 (Enter = 생략): " MSG
fi

# ---------------- 이전 앱 릴리스를 beta로 표시 ----------------
# 최신 릴리스(예: 1.2.1)만 정식으로 두고 나머지 앱 릴리스는 제목 앞에 beta + 프리릴리스로.
# 동글 펌웨어(firmware 태그)는 건드리지 않음. 새 버전을 release 한 "뒤에" 실행할 것.
if [ "$1" = "beta-old" ]; then
  REPO=hmnyarui2/elantra-ad-digital-dashboard
  LATEST_TAG=$(gh release view --repo "$REPO" --json tagName -q .tagName)
  LATEST_NAME=$(gh release view --repo "$REPO" --json name -q .name)
  case "$LATEST_NAME" in
    [0-9]*.[0-9]*-dev*) echo "최신 릴리스가 테스트 빌드 '$LATEST_NAME' 이에요."; exit 1;;
    [0-9]*.[0-9]*) ;;
    *) echo "최신 릴리스가 '$LATEST_NAME' 이에요. 1.2.1 같은 정식 버전을 먼저 release 한 뒤 실행하세요."; exit 1;;
  esac
  echo "정식으로 남길 최신: $LATEST_NAME ($LATEST_TAG)"
  gh release list --repo "$REPO" --limit 300 --json tagName,name -q '.[] | "\(.tagName)\t\(.name)"' |
  while IFS=$'\t' read -r tag name; do
    [ "$tag" = "firmware" ] && continue
    [ "$tag" = "$LATEST_TAG" ] && continue
    case "$name" in beta*) continue;; esac
    gh release edit "$tag" --repo "$REPO" --prerelease --title "beta $name" >/dev/null && echo "beta 표시: $name"
  done
  exit 0
fi

# ---------------- 폰의 CAN 기록 가져오기 ----------------
if [ "$1" = "logs" ]; then
  mkdir -p logs
  adb pull /sdcard/Android/data/kr.hmnya.gauge/files/. logs/
  ls -l logs/*.csv
  exit 0
fi

# ---------------- 도로망 지도 (단속카메라 맵매칭) ----------------
# maps/roads.bin.gz + maps/roads.json 을 GitHub 'roads' 릴리스에 올림 → 폰이 인터넷 잡히면 받음 (약 55MB, 데이터 망도).
# 지도 파일은 저장소에 커밋 안 함 (.gitignore의 maps/). 국토부 표준노드링크가 새로 나오면 다시 만들어서 올림.
if [ "$1" = "roads-release" ]; then
  REPO=hmnyarui2/elantra-ad-digital-dashboard
  command -v gh >/dev/null || { echo "gh가 없어요: brew install gh && gh auth login"; exit 1; }
  [ -f maps/roads.bin.gz ] && [ -f maps/roads.json ] || { echo "maps/roads.bin.gz, maps/roads.json 이 없어요"; exit 1; }
  gh release view roads --repo "$REPO" >/dev/null 2>&1 || \
    gh release create roads --repo "$REPO" --title "도로망 지도" --notes "단속카메라 맵매칭용 도로망(국토교통부 표준노드링크) + 단속카메라. 항상 이 릴리스의 파일을 덮어씀" --latest=false
  # 지도 먼저, json 나중 (json이 없는 지도를 가리키지 않게)
  gh release upload roads maps/roads.bin.gz --repo "$REPO" --clobber
  gh release upload roads maps/roads.json --repo "$REPO" --clobber
  echo "지도 올림: $(cat maps/roads.json) → 폰이 인터넷 잡히면 받음 (상태바에 '지도 받는 중')"
  exit 0
fi

# ---------------- 동글 펌웨어 ----------------
if [ "$1" = "fw-flash" ] || [ "$1" = "fw-release" ]; then
  REPO=hmnyarui2/elantra-ad-digital-dashboard
  FW=firmware/avante_can_dongle
  FQBN="esp32:esp32:esp32s3:USBMode=hwcdc,CDCOnBoot=cdc,FlashSize=16M,PartitionScheme=app3M_fat9M_16MB,PSRAM=opi"
  CLI=$(command -v arduino-cli || true)
  [ -z "$CLI" ] && CLI="/Applications/Arduino IDE.app/Contents/Resources/app/lib/backend/resources/arduino-cli"
  [ -x "$CLI" ] || { echo "arduino-cli를 못 찾았어요: brew install arduino-cli"; exit 1; }

  CODE=$(date +%Y%m%d%H%M)
  # 호환 앱 = 지금 VERSION (앱을 먼저 release 한 뒤 fw-release 하는 순서)
  {
    echo "#define FW_CODE ${CODE}ULL   // ./build.sh fw-release 가 빌드 시각(YYYYMMDDHHMM)으로 바꿔 씀"
    echo "#define FW_MIN_APP_MAJOR ${V_MAJ}   // 이 펌웨어와 맞는 최소 앱 버전 (VERSION 파일)"
    echo "#define FW_MIN_APP_MINOR ${V_MIN}"
    echo "#define FW_MIN_APP_PATCH ${V_PAT}"
  } > $FW/fw_version.h
  echo "동글 펌웨어 버전: $CODE (앱 $APPVER+ 호환)"
  rm -rf build/fw && mkdir -p build/fw
  "$CLI" compile -b "$FQBN" --output-dir build/fw $FW
  cp build/fw/avante_can_dongle.ino.bin build/fw/firmware.bin

  if [ "$1" = "fw-flash" ]; then
    PORT=$(ls /dev/cu.usbmodem* 2>/dev/null | head -1)
    [ -z "$PORT" ] && { echo "동글 USB 포트가 없어요"; exit 1; }
    "$CLI" upload -b "$FQBN" -p "$PORT" --input-dir build/fw $FW
    echo "USB로 올림: $CODE ($PORT)"
  else
    command -v gh >/dev/null || { echo "gh가 없어요: brew install gh && gh auth login"; exit 1; }
    printf '{"code":%s,"app":"%s"}\n' "$CODE" "$APPVER" > build/fw/firmware.json
    gh release view firmware --repo "$REPO" >/dev/null 2>&1 || \
      gh release create firmware --repo "$REPO" --title "동글 펌웨어" --notes "동글 OTA용. 항상 이 릴리스의 파일을 덮어씀" --latest=false
    # bin 먼저, json 나중 (json이 없는 bin을 가리키지 않게)
    gh release upload firmware build/fw/firmware.bin --repo "$REPO" --clobber
    gh release upload firmware build/fw/firmware.json --repo "$REPO" --clobber
    # 펌웨어는 릴리스 하나를 계속 덮어쓰니까, 메모는 위에 쌓아서 변경 이력으로 남김
    OLD=$(gh release view firmware --repo "$REPO" --json body -q .body 2>/dev/null || true)
    NOTES=$(printf -- '- **%s** %s · 앱 %s+\n%s' "$CODE" "${MSG:-(메모 없음)}" "$APPVER" "$OLD")
    gh release edit firmware --repo "$REPO" --notes "$NOTES" >/dev/null
    git_save "Firmware $CODE: ${MSG:-update}" || true
    echo "릴리스 완료: $CODE ${MSG:+($MSG)} → 동글이 정차 중 Wi-Fi 잡으면 업데이트 (시리얼에서 'ota'로 바로 확인 가능)"
  fi
  exit 0
fi

# API 26 이상 플랫폼 중 가장 높은 것
PLAT_DIR=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -t- -k2 -n | tail -1)
API=${PLAT_DIR##*-}
if [ -z "$PLAT_DIR" ] || [ "$API" -lt 26 ] 2>/dev/null; then
  echo "android-26 이상 플랫폼이 없어요. 먼저 실행:"
  echo "  sdkmanager \"platforms;android-28\""
  exit 1
fi
PLAT="$PLAT_DIR/android.jar"
echo "플랫폼: android-$API"

rm -rf build && mkdir -p build/obj build/dex
VCODE=$(date +%s)
if [ "$KIND" = "feat" ]; then VNAME="$V_MAJ.$((V_MIN + 1)).0"
elif [ "$KIND" = "fix" ]; then VNAME="$V_MAJ.$V_MIN.$((V_PAT + 1))"
else VNAME="$APPVER-dev"; fi
echo "빌드 버전: $VNAME"

echo "[1/5] 매니페스트"
ASSETS=(); [ -d assets ] && ASSETS=(-A assets)   # 폰트 등 (assets/fonts/*.ttf)
RES=()                                           # res/xml/device_admin.xml 등 (자바에서 R 클래스는 안 씀)
if [ -d res ]; then "$BT/aapt2" compile --dir res -o build/res.zip && RES=(build/res.zip); fi
"$BT/aapt2" link -o build/base.apk -I "$PLAT" --manifest AndroidManifest.xml "${ASSETS[@]}" "${RES[@]}" \
  --min-sdk-version 26 --target-sdk-version 28 --replace-version --version-code "$VCODE" --version-name "$VNAME"

echo "[2/5] 자바 컴파일"
"$JAVA_HOME/bin/javac" -nowarn -encoding UTF-8 -source 8 -target 8 \
  -classpath "$PLAT" -d build/obj src/kr/hmnya/gauge/*.java 2>&1 | grep -v "warning:" || true
ls build/obj/kr/hmnya/gauge/MainActivity.class >/dev/null

echo "[3/5] dex"
"$JAVA_HOME/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 26 --lib "$PLAT" --output build/dex build/obj/kr/hmnya/gauge/*.class
(cd build/dex && zip -q ../base.apk classes.dex)

echo "[4/5] 정렬"
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

echo "[5/5] 서명"
if [ ! -f gauge.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore gauge.keystore -storepass android -keypass android \
    -alias gauge -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=avante-gauge" >/dev/null
fi
"$BT/apksigner" sign --ks gauge.keystore --ks-pass pass:android --key-pass pass:android \
  --out build/avante-gauge.apk build/aligned.apk

echo "완료: build/avante-gauge.apk"

if [ "$1" = "install" ]; then
  echo "--- 폰에 설치 ---"
  adb devices
  adb install -r build/avante-gauge.apk
  adb shell am force-stop kr.hmnya.gauge
  adb shell am start -n kr.hmnya.gauge/.MainActivity
  echo "폰에 깔린 버전: $(adb shell dumpsys package kr.hmnya.gauge | grep versionName | tr -d ' ')"
  echo "방금 빌드한 버전: versionName=$VNAME  (같아야 정상, 앱 오른쪽 아래에도 표시됨)"
fi

if [ "$1" = "release" ]; then
  REPO=hmnyarui2/elantra-ad-digital-dashboard
  command -v gh >/dev/null || { echo "gh가 없어요: brew install gh && gh auth login"; exit 1; }
  printf '{"code":%s,"name":"%s"}\n' "$VCODE" "$VNAME" > build/version.json
  # 새 번호를 VERSION에 적고 소스와 같이 커밋·푸시 → 그 커밋으로 릴리스. 실패하면 번호 되돌림
  echo "$VNAME" > VERSION
  if ! git_save "$VNAME: ${MSG:-release}"; then echo "$APPVER" > VERSION; exit 1; fi
  if ! gh release create "v$VCODE" build/avante-gauge.apk build/version.json \
      --repo "$REPO" --target main --title "$VNAME" --notes "${MSG:-게이지 앱 $VNAME}" --latest; then
    echo "릴리스 실패. 소스 커밋은 올라갔고 VERSION은 $VNAME 상태 → 다시 하려면: echo $APPVER > VERSION 후 재실행"
    exit 1
  fi
  echo "릴리스 완료: $VNAME ${MSG:+($MSG)} → 폰이 인터넷 잡히면 1~10분 안에 업데이트 알림"
fi
