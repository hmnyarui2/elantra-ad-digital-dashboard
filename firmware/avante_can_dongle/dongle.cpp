/*
 * 아반떼 게이지 CAN 동글 펌웨어 (Waveshare ESP32-S3-RS485-CAN)
 *
 * 1) 스니퍼: 차 CAN을 '듣기만' 하면서(listen-only, ACK도 안 보냄) USB 시리얼로 보여줌
 * 2) BLE 송신: 게이지 앱이 쓰는 ID만 골라 폰으로 보냄 (앱 Config.java와 같은 규격)
 *
 * 보드: CAN TX=GPIO15, RX=GPIO16 (절연 CAN 단자 H/L)
 * 3) 무선 업데이트(OTA): 정차 중에 저장된 Wi-Fi(핫스팟)가 보이면 GitHub에서 새 펌웨어를 받음
 *
 * 시리얼 115200, 입력 후 Enter:
 *   s 요약표(기본, 1초마다)   r 프레임 전부 출력(CSV)   q 조용히
 *   c 바뀐 바이트 표시 초기화   m 표시선 찍기(테스트 단계 구분용)
 *   b 속도 바꾸기(500k→250k→125k→100k→1M)   h 도움말
 *   wifi 이름 비번   Wi-Fi 저장 (이름에 띄어쓰기 있어도 됨, 마지막 칸이 비번)
 *   wifi             저장된 Wi-Fi 보기      wifi clear   지우기
 *   ota              지금 바로 업데이트 확인   ver   펌웨어 버전
 */
#include <Arduino.h>
#include "driver/twai.h"
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <WiFi.h>
#include <NetworkClientSecure.h>
#include <HTTPClient.h>
#include <HTTPUpdate.h>
#include <Preferences.h>
#include "esp_ota_ops.h"
#include "fw_version.h"   // FW_CODE (build.sh fw-release가 날짜로 써 넣음)

#ifndef FW_CODE
#define FW_CODE 0ULL
#endif
#ifndef FW_MIN_APP_MAJOR
#define FW_MIN_APP_MAJOR 0
#define FW_MIN_APP_MINOR 0
#endif
#ifndef FW_MIN_APP_PATCH
#define FW_MIN_APP_PATCH 0
#endif

// ---------------- 설정 ----------------
#define CAN_TX_PIN GPIO_NUM_15
#define CAN_RX_PIN GPIO_NUM_16

static const char* BLE_NAME = "AVANTE-CAN";
static const char* SVC_UUID = "a0c4e5f0-6a1d-4b8e-9f3a-1c2d3e4f5a60";
static const char* CHR_UUID = "a0c4e5f1-6a1d-4b8e-9f3a-1c2d3e4f5a60";
// CAN 진단용: 앱이 1을 쓰면 전체 ID 요약을 보내기 시작, 0이면 멈춤
static const char* DIAG_UUID = "a0c4e5f2-6a1d-4b8e-9f3a-1c2d3e4f5a60";

// 폰으로 보낼 ID (EMS11 RPM·속도, EMS12 수온·클러치·브레이크·액셀, ESP12 G·유압, EMS19 부스트, WHL_SPD11 바퀴속도,
//              EMS15/EMS5 흡기온(둘 중 들어오는 것), TPMS11 공기압, CGW1 후진, EMS14 배터리·경고등)
static const uint32_t SEND_IDS[] = {0x316, 0x329, 0x220, 0x492, 0x386, 0x547, 0x2A0, 0x593, 0x541, 0x545};
static const int N_SEND = sizeof(SEND_IDS) / sizeof(SEND_IDS[0]);
static const uint32_t BLE_PERIOD_MS = 10;   // 10ms마다 바뀐 프레임 묶어서 전송

// 무선 업데이트: 앱과 같은 저장소의 'firmware' 릴리스
static const char* FW_JSON_URL = "https://github.com/hmnyarui2/elantra-ad-digital-dashboard/releases/download/firmware/firmware.json";
static const char* FW_BIN_URL  = "https://github.com/hmnyarui2/elantra-ad-digital-dashboard/releases/download/firmware/firmware.bin";
static const uint32_t OTA_RETRY_MS = 60 * 1000;        // Wi-Fi 못 찾으면 1분 뒤 다시
static const uint32_t OTA_INTERVAL_MS = 30 * 60 * 1000; // 확인 성공하면 30분 뒤 다시

struct Rate { const char* name; twai_timing_config_t t; };
static const Rate RATES[] = {
  {"500k", TWAI_TIMING_CONFIG_500KBITS()},
  {"250k", TWAI_TIMING_CONFIG_250KBITS()},
  {"125k", TWAI_TIMING_CONFIG_125KBITS()},
  {"100k", TWAI_TIMING_CONFIG_100KBITS()},
  {"1M",   TWAI_TIMING_CONFIG_1MBITS()},
};
static const int N_RATES = sizeof(RATES) / sizeof(RATES[0]);

// ---------------- 상태 ----------------
static int rateIdx = 0;
static bool canOk = false;
static bool everGotFrame = false;
static uint32_t rateStartMs = 0;

enum Mode { MODE_SUMMARY, MODE_RAW, MODE_QUIET };
static Mode mode = MODE_SUMMARY;
static uint32_t markNo = 0;

struct IdStat {
  uint32_t id;
  bool ext;
  uint8_t dlc;
  uint8_t data[8];
  uint8_t changed[8];   // 'c' 이후 바뀐 비트 누적
  uint32_t total;
  uint32_t win;         // 이번 1초 동안 개수
  float hz;
};
static const int MAX_IDS = 160;
static IdStat ids[MAX_IDS];
static int nIds = 0;
static uint32_t framesWin = 0, framesPerSec = 0;

// BLE 송신 버퍼: ID별 최신값 + 바뀜 표시
static uint8_t sendData[N_SEND][8];
static uint8_t sendDlc[N_SEND];
static bool sendDirty[N_SEND];

static BLECharacteristic* chr = nullptr;
static BLECharacteristic* diagChr = nullptr;
static volatile bool diagOn = false;
static volatile bool bleConnected = false;
static uint32_t blePackets = 0, blePktWin = 0, blePktPerSec = 0;

// 정차 판단용 (EMS11)
static volatile uint32_t lastFrameMs = 0;
static volatile float rpmNow = 0;
static volatile uint8_t speedNow = 0;

// OTA
static Preferences prefs;
static String wifiSsid, wifiPass;
static volatile bool otaKick = false;
// 폰에 알려 줄 OTA 상태 (정보 레코드 0x7FD)
enum OtaState : uint8_t { OTA_IDLE = 0, OTA_WIFI = 1, OTA_NO_WIFI = 2, OTA_CHECK = 3, OTA_LATEST = 4,
                          OTA_DOWNLOAD = 5, OTA_FAIL = 6, OTA_DEFER = 7, OTA_NO_SSID = 8, OTA_REBOOT = 9 };
static volatile uint8_t otaState = OTA_IDLE, otaProg = 0;
static bool appMarkedValid = false;

// ---------------- 이름표 (opendbc hyundai_2015_ccan 기준) ----------------
static const char* idName(uint32_t id) {
  switch (id) {
    case 0x316: return "EMS11 RPM/속도";
    case 0x329: return "EMS12 수온/클러치/페달";
    case 0x260: return "EMS16";
    case 0x280: return "EMS13 흡기";
    case 0x545: return "EMS14 전압";
    case 0x492: return "EMS19 부스트/유온";
    case 0x18F: return "EMS_H12 변속권장/기어?";
    case 0x220: return "ESP12 G/브레이크유압";
    case 0x153: return "TCS11";
    case 0x394: return "TCS13 브레이크";
    case 0x507: return "TCS15 ESC";
    case 0x386: return "WHL_SPD11 바퀴속도";
    case 0x387: return "WHL_PUL11";
    case 0x2B0: return "SAS11 조향각";
    case 0x251: return "MDPS12";
    case 0x4F1: return "CLU11";
    case 0x5B0: return "CLU12 주행거리";
    case 0x50C: return "CLU13 연료";
    case 0x52A: return "CLU15";
    case 0x541: return "CGW1 키/문/등화";
    case 0x553: return "CGW2";
    case 0x593: return "TPMS11";
    case 0x383: return "FATC11 외기온";
    case 0x523: return "GW_SWRC 핸들버튼";
    case 0x549: return "BAT11";
    default: return "";
  }
}

// ---------------- CAN ----------------
static void canStart() {
  if (canOk) {
    twai_stop();
    twai_driver_uninstall();
    canOk = false;
  }
  // LISTEN_ONLY: 버스에 아무것도 안 보냄 (ACK 포함). 차에 영향 없음.
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(CAN_TX_PIN, CAN_RX_PIN, TWAI_MODE_LISTEN_ONLY);
  g.rx_queue_len = 256;
  twai_timing_config_t t = RATES[rateIdx].t;
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g, &t, &f) == ESP_OK && twai_start() == ESP_OK) {
    canOk = true;
    Serial.printf("[CAN] %s listen-only 시작\n", RATES[rateIdx].name);
  } else {
    Serial.println("[CAN] 시작 실패");
  }
  rateStartMs = millis();
}

static IdStat* findOrAdd(uint32_t id, bool ext) {
  for (int i = 0; i < nIds; i++) if (ids[i].id == id && ids[i].ext == ext) return &ids[i];
  if (nIds >= MAX_IDS) return nullptr;
  // ID 순으로 끼워 넣기
  int pos = nIds;
  while (pos > 0 && ids[pos - 1].id > id) { ids[pos] = ids[pos - 1]; pos--; }
  memset(&ids[pos], 0, sizeof(IdStat));
  ids[pos].id = id;
  ids[pos].ext = ext;
  nIds++;
  return &ids[pos];
}

static void onFrame(const twai_message_t& m) {
  everGotFrame = true;
  framesWin++;
  lastFrameMs = millis();
  uint8_t dlc = m.data_length_code > 8 ? 8 : m.data_length_code;
  if (!m.extd && m.identifier == 0x316 && dlc >= 7) {
    rpmNow = (m.data[2] | (m.data[3] << 8)) * 0.25f;
    speedNow = m.data[6];
  }

  IdStat* s = findOrAdd(m.identifier, m.extd);
  if (s) {
    if (s->total > 0)
      for (int i = 0; i < 8; i++) s->changed[i] |= (s->data[i] ^ m.data[i]);
    memcpy(s->data, m.data, 8);
    s->dlc = dlc;
    s->total++;
    s->win++;
  }

  if (!m.extd) {
    for (int k = 0; k < N_SEND; k++) {
      if (SEND_IDS[k] == m.identifier) {
        memcpy(sendData[k], m.data, 8);
        sendDlc[k] = dlc;
        sendDirty[k] = true;
      }
    }
  }

  if (mode == MODE_RAW) {
    char buf[64];
    int n = snprintf(buf, sizeof(buf), "%lu,%03lX,%u", (unsigned long)millis(), (unsigned long)m.identifier, dlc);
    for (int i = 0; i < dlc; i++) n += snprintf(buf + n, sizeof(buf) - n, ",%02X", m.data[i]);
    Serial.println(buf);
  }
}

// ---------------- BLE ----------------
class DiagCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    String v = c->getValue();
    if (!v.length()) return;
    if (v[0] == 2) {              // 폰 앱의 '동글 업데이트' 버튼
      otaKick = true;
      Serial.println("[OTA] 폰에서 업데이트 확인 요청");
      return;
    }
    diagOn = v[0] == 1;
    Serial.printf("[진단] 폰 요청: %s\n", diagOn ? "시작" : "멈춤");
  }
};

class ServerCb : public BLEServerCallbacks {
  void onConnect(BLEServer*) override { bleConnected = true; }
  void onDisconnect(BLEServer* s) override {
    bleConnected = false;
    diagOn = false;
    delay(100);
    s->getAdvertising()->start();   // 끊기면 다시 광고
  }
};

static void bleStart() {
  BLEDevice::init(BLE_NAME);
  BLEDevice::setMTU(247);
  BLEServer* srv = BLEDevice::createServer();
  srv->setCallbacks(new ServerCb());
  BLEService* svc = srv->createService(SVC_UUID);
  chr = svc->createCharacteristic(CHR_UUID, BLECharacteristic::PROPERTY_NOTIFY | BLECharacteristic::PROPERTY_READ);
  chr->addDescriptor(new BLE2902());
  diagChr = svc->createCharacteristic(DIAG_UUID, BLECharacteristic::PROPERTY_NOTIFY | BLECharacteristic::PROPERTY_WRITE |
                                                 BLECharacteristic::PROPERTY_WRITE_NR);
  diagChr->addDescriptor(new BLE2902());
  diagChr->setCallbacks(new DiagCb());
  svc->start();
  BLEAdvertising* adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID);
  adv->setScanResponse(true);
  adv->start();
  Serial.printf("[BLE] '%s' 광고 시작\n", BLE_NAME);
}

// 진단: 25ms마다 ID 18개씩 돌아가며 전송 (ID 60개면 0.1초에 한 바퀴)
// [ID하위][ID상위][DLC][데이터8][누적개수 하위][상위] × N (13바이트)
static void diagFlush() {
  static int cursor = 0;
  if (!diagOn || !bleConnected || !diagChr || nIds == 0) return;
  uint8_t pkt[13 * 18];
  int len = 0;
  int sent = 0;
  while (sent < 18 && sent < nIds) {
    if (cursor >= nIds) cursor = 0;
    IdStat& st = ids[cursor++];
    sent++;
    if (st.ext) continue;   // 확장 ID는 생략 (C-CAN은 전부 11비트)
    pkt[len++] = st.id & 0xFF;
    pkt[len++] = (st.id >> 8) & 0xFF;
    pkt[len++] = st.dlc;
    memcpy(pkt + len, st.data, 8);
    len += 8;
    pkt[len++] = st.total & 0xFF;
    pkt[len++] = (st.total >> 8) & 0xFF;
  }
  if (len == 0) return;
  diagChr->setValue(pkt, len);
  diagChr->notify();
}

// 바뀐 프레임만 묶어서 [ID하위][ID상위][DLC][데이터8] × N
static void bleFlush() {
  if (!bleConnected || !chr) return;
  uint8_t pkt[11 * (N_SEND + 2)];
  int len = 0;

  // 1초마다 동글 정보 (가짜 ID 0x7FE): d0..d5 펌웨어 버전, d6 CAN 속도 번호, d7 상태비트
  static uint32_t lastInfo = 0;
  if (millis() - lastInfo >= 1000) {
    lastInfo = millis();
    uint64_t v = FW_CODE;
    pkt[len++] = 0xFE; pkt[len++] = 0x07; pkt[len++] = 8;
    for (int i = 0; i < 6; i++) pkt[len++] = (v >> (8 * i)) & 0xFF;
    pkt[len++] = rateIdx;
    pkt[len++] = (canOk ? 1 : 0) | (everGotFrame ? 2 : 0) | (wifiSsid.length() ? 4 : 0);
    // 가짜 ID 0x7FD: d0 OTA 상태, d1 진행률 %, d2.d3.d4 호환 최소 앱 버전 (예: 1.2.1)
    pkt[len++] = 0xFD; pkt[len++] = 0x07; pkt[len++] = 8;
    pkt[len++] = otaState;
    pkt[len++] = otaProg;
    pkt[len++] = FW_MIN_APP_MAJOR;
    pkt[len++] = FW_MIN_APP_MINOR;
    pkt[len++] = FW_MIN_APP_PATCH;
    for (int i = 0; i < 3; i++) pkt[len++] = 0;
  }
  for (int k = 0; k < N_SEND; k++) {
    if (!sendDirty[k]) continue;
    sendDirty[k] = false;
    pkt[len++] = SEND_IDS[k] & 0xFF;
    pkt[len++] = (SEND_IDS[k] >> 8) & 0xFF;
    pkt[len++] = sendDlc[k];
    memcpy(pkt + len, sendData[k], 8);
    len += 8;
  }
  if (len == 0) return;
  chr->setValue(pkt, len);
  chr->notify();
  blePackets++;
  blePktWin++;
}

// ---------------- 무선 업데이트 (OTA) ----------------
// 새 펌웨어로 부팅하면 30초 동안 '시험 운행'. 그 전에 죽으면 부트로더가 이전 펌웨어로 되돌림.
extern "C" bool verifyRollbackLater() { return true; }

static bool parked() {
  // CAN이 3초 넘게 조용하면(시동 꺼짐) 또는 RPM 0·속도 0
  return millis() - lastFrameMs > 3000 || (rpmNow < 1 && speedNow == 0);
}

static void wifiOff() {
  WiFi.disconnect(true);
  WiFi.mode(WIFI_OFF);
}

// 반환: true = 서버까지 확인 완료, false = Wi-Fi 못 잡음 등
static bool otaCheck(bool verbose) {
  otaState = OTA_WIFI; otaProg = 0;
  WiFi.mode(WIFI_STA);
  WiFi.begin(wifiSsid.c_str(), wifiPass.c_str());
  uint32_t t0 = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - t0 < 12000) vTaskDelay(pdMS_TO_TICKS(200));
  if (WiFi.status() != WL_CONNECTED) {
    if (verbose) Serial.printf("[OTA] Wi-Fi '%s' 못 잡음\n", wifiSsid.c_str());
    otaState = OTA_NO_WIFI;
    wifiOff();
    return false;
  }

  otaState = OTA_CHECK;
  NetworkClientSecure cli;
  cli.setInsecure();   // 인증서 검사 생략 (본인 핫스팟에서만 받음)
  HTTPClient http;
  http.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
  http.setTimeout(10000);
  uint64_t remote = 0;
  if (http.begin(cli, FW_JSON_URL)) {
    int code = http.GET();
    if (code == 200) {
      String body = http.getString();
      int i = body.indexOf("\"code\"");
      if (i >= 0) {
        i = body.indexOf(':', i);
        if (i >= 0) remote = strtoull(body.c_str() + i + 1, nullptr, 10);
      }
    } else if (verbose) {
      Serial.printf("[OTA] 버전 확인 실패 HTTP %d\n", code);
    }
    http.end();
  }
  if (remote == 0) { otaState = OTA_FAIL; wifiOff(); return true; }   // 아직 릴리스 없음 등 → 30분 뒤

  if (remote <= FW_CODE) {
    if (verbose) Serial.printf("[OTA] 최신 버전 (%llu)\n", (unsigned long long)FW_CODE);
    otaState = OTA_LATEST;
    wifiOff();
    return true;
  }
  if (!parked()) { otaState = OTA_DEFER; wifiOff(); return false; }

  Serial.printf("[OTA] 새 펌웨어 %llu 받는 중... (현재 %llu)\n", (unsigned long long)remote, (unsigned long long)FW_CODE);
  httpUpdate.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
  httpUpdate.rebootOnUpdate(true);   // 성공하면 바로 재부팅
  otaState = OTA_DOWNLOAD;
  httpUpdate.onProgress([](int cur, int total) {
    otaProg = total > 0 ? (uint8_t)(cur * 100LL / total) : 0;
    if (otaProg >= 100) otaState = OTA_REBOOT;
  });
  t_httpUpdate_return r = httpUpdate.update(cli, FW_BIN_URL);
  if (r == HTTP_UPDATE_FAILED) {
    Serial.printf("[OTA] 실패: %s\n", httpUpdate.getLastErrorString().c_str());
    otaState = OTA_FAIL;
  }
  wifiOff();
  return true;
}

static void otaTask(void*) {
  vTaskDelay(pdMS_TO_TICKS(20000));   // 부팅 직후엔 CAN·BLE 먼저
  uint32_t nextAt = 0;
  for (;;) {
    bool forced = otaKick;
    if (forced) otaKick = false;
    if (wifiSsid.length() && (forced || (int32_t)(millis() - nextAt) >= 0)) {
      if (!parked()) {
        if (forced) { Serial.println("[OTA] 주행 중이라 미룸 (정차하면 확인)"); otaState = OTA_DEFER; }
        nextAt = millis() + OTA_RETRY_MS;
      } else {
        bool ok = otaCheck(forced);
        nextAt = millis() + (ok ? OTA_INTERVAL_MS : OTA_RETRY_MS);
      }
    } else if (forced) {
      Serial.println("[OTA] Wi-Fi가 저장 안 됨. 'wifi 이름 비번' 입력");
      otaState = OTA_NO_SSID;
    }
    vTaskDelay(pdMS_TO_TICKS(1000));
  }
}

static void otaStart() {
  prefs.begin("dongle", false);
  wifiSsid = prefs.getString("ssid", "");
  wifiPass = prefs.getString("pass", "");
  WiFi.mode(WIFI_OFF);
  xTaskCreatePinnedToCore(otaTask, "ota", 12288, nullptr, 1, nullptr, 0);
}

// 30초 버티면 이 펌웨어를 '정상'으로 확정 (롤백 취소)
static void otaConfirm() {
  if (appMarkedValid || millis() < 30000 || !canOk) return;
  appMarkedValid = true;
  const esp_partition_t* p = esp_ota_get_running_partition();
  esp_ota_img_states_t st;
  if (esp_ota_get_state_partition(p, &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
    esp_ota_mark_app_valid_cancel_rollback();
    Serial.println("[OTA] 새 펌웨어 정상 확인");
  } else {
    esp_ota_mark_app_valid_cancel_rollback();
  }
}

// ---------------- 시리얼 출력 ----------------
static void printHelp() {
  Serial.println();
  Serial.println("=== 아반떼 CAN 동글 ===");
  Serial.println(" s 요약표(1초마다)  r 프레임 전부(CSV: ms,ID,DLC,데이터)  q 조용히");
  Serial.println(" c 바뀐 바이트 표시 초기화  m 표시선  b 속도 바꾸기  h 도움말");
  Serial.println(" wifi 이름 비번 (Wi-Fi 저장)  wifi (보기)  wifi clear  ota (지금 확인)  ver");
  Serial.printf(" 펌웨어 %llu  Wi-Fi %s\n", (unsigned long long)FW_CODE, wifiSsid.length() ? wifiSsid.c_str() : "(없음)");
  Serial.println(" 요약표 '바뀜' 칸: c 누른 뒤 값이 바뀐 바이트는 XX, 그대로면 ..");
  Serial.println();
}

static void printSummary() {
  twai_status_info_t st;
  bool haveSt = canOk && twai_get_status_info(&st) == ESP_OK;
  Serial.printf("\n--- %.1fs  %s  %lu프레임/s  ID %d개  수신오류 %lu  버스 %s  BLE %s (%lu패킷/s)\n",
                millis() / 1000.0f, RATES[rateIdx].name, (unsigned long)framesPerSec, nIds,
                haveSt ? (unsigned long)st.rx_error_counter : 0UL,
                !haveSt ? "?" : st.state == TWAI_STATE_RUNNING ? "정상" : st.state == TWAI_STATE_BUS_OFF ? "BUS-OFF" : "복구중",
                bleConnected ? "연결됨" : "대기", (unsigned long)blePktPerSec);
  if (nIds == 0) {
    Serial.println("아직 프레임 없음. 시동/키 ON, H·L 배선, 속도(b) 확인");
    return;
  }
  Serial.println(" ID    DLC   Hz     데이터                    바뀜(c 이후)              이름");
  for (int i = 0; i < nIds; i++) {
    IdStat& s = ids[i];
    char data[32] = "", chg[32] = "";
    int a = 0, b = 0;
    for (int j = 0; j < 8; j++) {
      if (j < s.dlc) {
        a += snprintf(data + a, sizeof(data) - a, "%02X ", s.data[j]);
        b += snprintf(chg + b, sizeof(chg) - b, "%s ", s.changed[j] ? "XX" : "..");
      } else {
        a += snprintf(data + a, sizeof(data) - a, "   ");
        b += snprintf(chg + b, sizeof(chg) - b, "   ");
      }
    }
    Serial.printf(" %s%03lX  %u  %6.1f  %s %s %s\n", s.ext ? "x" : " ", (unsigned long)s.id, s.dlc, s.hz, data, chg, idName(s.id));
  }
}

static void handleKey(char c) {
  switch (c) {
    case 's': mode = MODE_SUMMARY; Serial.println("[모드] 요약표"); break;
    case 'r': mode = MODE_RAW; Serial.println("[모드] 프레임 전부 (ms,ID,DLC,데이터)"); break;
    case 'q': mode = MODE_QUIET; Serial.println("[모드] 조용히"); break;
    case 'c':
      for (int i = 0; i < nIds; i++) memset(ids[i].changed, 0, 8);
      Serial.println("[바뀜 초기화]");
      break;
    case 'm':
      Serial.printf("########## 표시 %lu @ %lu ms ##########\n", (unsigned long)++markNo, (unsigned long)millis());
      break;
    case 'b':
      rateIdx = (rateIdx + 1) % N_RATES;
      nIds = 0;
      canStart();
      break;
    case 'h': printHelp(); break;
    default: break;
  }
}

static void handleLine(String s) {
  s.trim();
  if (s.length() == 0) return;
  if (s.length() == 1) { handleKey(s[0]); return; }
  if (s.startsWith("wifi")) {
    String rest = s.substring(4);
    rest.trim();
    if (rest.length() == 0) {
      Serial.printf("[Wi-Fi] 저장된 이름: %s\n", wifiSsid.length() ? wifiSsid.c_str() : "(없음)");
    } else if (rest == "clear") {
      wifiSsid = ""; wifiPass = "";
      prefs.remove("ssid"); prefs.remove("pass");
      Serial.println("[Wi-Fi] 지움");
    } else {
      int sp = rest.lastIndexOf(' ');
      if (sp < 0) { wifiSsid = rest; wifiPass = ""; }   // 비번 없는 Wi-Fi
      else { wifiSsid = rest.substring(0, sp); wifiPass = rest.substring(sp + 1); }
      wifiSsid.trim();
      prefs.putString("ssid", wifiSsid);
      prefs.putString("pass", wifiPass);
      Serial.printf("[Wi-Fi] 저장: '%s' (비번 %d자). 'ota' 입력하면 바로 확인\n", wifiSsid.c_str(), wifiPass.length());
    }
  } else if (s == "ota") {
    otaKick = true;
    Serial.println("[OTA] 확인 시작...");
  } else if (s == "ver") {
    const esp_partition_t* p = esp_ota_get_running_partition();
    Serial.printf("[버전] %llu  (%s)\n", (unsigned long long)FW_CODE, p ? p->label : "?");
  } else {
    Serial.printf("모르는 명령: %s  (h 도움말)\n", s.c_str());
  }
}

// ---------------- 메인 ----------------
void setup() {
  Serial.begin(115200);
  Serial.setTxTimeoutMs(0);   // USB 안 꽂혀 있어도 멈추지 않게
  delay(300);
  otaStart();
  printHelp();
  canStart();
  bleStart();
  enableLoopWDT();   // loop가 멈추면 재부팅 (새 펌웨어면 이전 버전으로 복구)
}

void loop() {
  uint32_t now = millis();

  // CAN 수신 (쌓인 것 전부)
  if (canOk) {
    twai_message_t m;
    while (twai_receive(&m, 0) == ESP_OK) onFrame(m);

    uint32_t alerts;
    if (twai_read_alerts(&alerts, 0) == ESP_OK && (alerts & TWAI_ALERT_BUS_OFF)) {
      twai_initiate_recovery();
    }
  }

  // 한 번도 못 받았으면 3초마다 다음 속도로 자동 시도 (500k → 250k → ...)
  if (!everGotFrame && now - rateStartMs > 3000) {
    rateIdx = (rateIdx + 1) % N_RATES;
    canStart();
  }

  // BLE 10ms 묶음 전송
  static uint32_t lastBle = 0;
  if (now - lastBle >= BLE_PERIOD_MS) {
    lastBle = now;
    bleFlush();
  }
  static uint32_t lastDiag = 0;
  if (now - lastDiag >= 25) {
    lastDiag = now;
    diagFlush();
  }

  // 1초마다 통계
  static uint32_t lastSec = 0;
  if (now - lastSec >= 1000) {
    float dt = (now - lastSec) / 1000.0f;
    lastSec = now;
    for (int i = 0; i < nIds; i++) { ids[i].hz = ids[i].win / dt; ids[i].win = 0; }
    framesPerSec = framesWin; framesWin = 0;
    blePktPerSec = blePktWin; blePktWin = 0;
    if (mode == MODE_SUMMARY) printSummary();
  }

  // 시리얼: Enter 또는 0.2초 입력 멈춤으로 한 줄 처리
  static String line;
  static uint32_t lastCharMs = 0;
  while (Serial.available()) {
    char c = (char)Serial.read();
    if (c == '\r' || c == '\n') { handleLine(line); line = ""; }
    else if (line.length() < 120) { line += c; lastCharMs = now; }
  }
  if (line.length() && now - lastCharMs > 200) { handleLine(line); line = ""; }

  otaConfirm();
  delay(1);
}
