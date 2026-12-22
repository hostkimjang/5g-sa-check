# LTE에서 SA로 돌아오지 않을 때 확인할 것

**같은 장소에서 비행기 모드를 해제한 뒤 SA에 붙었다면 그 시점에 해당 단말과 회선이 SA에 접속할 수 있었다는 근거입니다.** 그 직전에도 단말이 같은 5G 셀을 측정했는지, LTE에 머문 이유가 무엇인지는 이것만으로 알 수 없습니다.

## 밴드와 접속 상태를 구분하기

| 보이는 정보 | 해석할 수 있는 범위 |
| --- | --- |
| LTE B8, `EARFCN` | LTE 무선 채널입니다. 주변 목록의 `N1>` 같은 행 번호와 실제 `Band/BW` 열을 구분하세요. |
| `n78` 또는 NR 항목의 `Band 78` | 5G NR의 주파수 대역입니다. SA와 NSA 양쪽에서 사용할 수 있습니다. |
| `EN-DC Support`, `NR_Mode NSA`와 함께 `SCG Release`, 비어 있는 NR 밴드·채널 | LTE와 NR을 묶는 기능에 관한 표시입니다. 그 순간 활성 NR 보조 셀을 확인할 근거가 부족합니다. |
| LTE가 주 셀이고 NR 보조 셀 정보가 유효함 | LTE 기반의 이중 연결일 수 있습니다. NR이 별도의 SA 주 셀로 등록됐다는 뜻은 아닙니다. |
| 앱의 SA 표시 | 안드로이드가 현재 데이터 망 유형을 NR로 보고했습니다. 단말 진단 화면의 5G 등록 절차 완료 시점과는 차이가 날 수 있습니다. |

진단 화면의 필드명과 갱신 시점은 제조사·모뎀에 따라 달라질 수 있습니다. [LTE 채널 번호 표](https://www.etsi.org/deliver/etsi_ts/136100_136199/136101/17.12.00_60/ts_136101v171200p.pdf#page=189)와 [NR 밴드 표](https://www.etsi.org/deliver/etsi_ts/138100_138199/13810101/15.22.00_60/ts_13810101v152200p.pdf#page=19)도 별개입니다. 안드로이드의 [NSA 표시 값](https://developer.android.com/reference/android/telephony/TelephonyDisplayInfo#OVERRIDE_NETWORK_TYPE_NR_NSA)은 EN-DC를 지원하는 경우와 실제 보조 셀에 연결된 경우를 모두 포함할 수 있습니다. [AOSP의 NR 상태 설명](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/telephony/java/android/telephony/NetworkRegistrationInfo.java#165)도 두 상태를 구분합니다.

## 국내 기지국을 지도에서 확인하는 방법

- [한국방송통신전파진흥원 전파누리의 이동통신 무선국 찾기](https://spectrummap.kr/gis/mobile_service.do?menuNo=300480)에서 주변 무선국을 확인할 수 있습니다. 앱에서 이 지도를 여는 링크는 메뉴 번호만 포함합니다. 화면에 보이는 가까운 무선국이 내 휴대폰이 접속한 안테나라고 단정할 수 없습니다.
- [OpenCellID 국가별 통계](https://opencellid.org/stats.php)에는 한국에서 수집한 셀도 있습니다. 커뮤니티가 관측한 셀 수와 물리적인 기지국 수는 다릅니다. 특히 한국 NR에 대해 등록된 자료가 적습니다. [셀 위치 조회](https://wiki.opencellid.org/docs/api/cell-position)는 국가·통신사·지역·셀 식별값 등을 사용합니다. SA 체크는 원래 셀 ID를 저장하거나 외부에 조회하지 않습니다. 화면에 보이는 셀 코드는 이 앱을 설치한 기기 안에서 기록을 구분할 때만 씁니다.
- 이 자료들만으로 국내 3사의 모든 LTE·5G 셀 식별값을 실제 안테나 좌표와 바로 연결할 수 있는 공개 DB는 확인하지 못했습니다. 전파누리와 OpenCellID의 결과를 앱의 추정에 섞지 않습니다.

### 이동 측정으로 후보를 좁히는 원리

휴대폰이 있는 지점에서 방향각을 재는 대신, 서로 다른 여러 지점에서 **같은 주 셀까지의 거리 단서**를 비교합니다. 한곳에서 LTE·SA를 여러 번 오가거나 n78이 보인다는 정보만으로 기지국 위치를 구할 수 없습니다.

1. Android의 [LTE Timing Advance](https://developer.android.com/reference/android/telephony/CellSignalStrengthLte#getTimingAdvance())는 단말의 송신 시점을 맞추는 값입니다. 활성 RRC 연결이 없으면 값이 없을 수 있습니다. [3GPP TS 36.213 4.2절](https://www.etsi.org/deliver/etsi_TS/136200_136299/136213/16.11.00_60/ts_136213v161100p.pdf#page=14)의 시간 단위를 적용하면 한 단계는 편도 약 78m에 해당합니다. [네덜란드 통계청의 연구 2.3절](https://www.cbs.nl/-/media/_pdf/2020/22/cbds_working_paper_location_estimation.pdf#page=10)에서도 거리 구간과 측정 오차를 설명합니다. 반사·중계·실내 환경 때문에 직선거리와 차이가 생깁니다.
2. 선택일 끝까지 보관 중인 같은 데이터 SIM·셀 코드·망 종류·채널의 최근 표본을 최대 600건 읽습니다. 기준점에서 8km 안에 있는 측정값 중 25m 이내에 겹치는 지점을 합쳐 최대 160곳을 봅니다. 겹치면 TA가 있는 지점을 우선합니다. 같은 채널의 LTE·NSA는 LTE 주 셀 기준입니다.
3. LTE TA가 있는 지점이 네 곳 이상이고 서로 다른 값이 있을 때, 가까운 측정 지점 주변을 격자로 나눠 거리 오차가 작은 위치를 찾습니다. 위치 정확도를 반영하고 개별 측정의 과도한 오차가 결과를 좌우하지 않게 합니다. 유효 지점이 네 곳 미만이거나 전체의 80% 미만, 거의 직선으로 분포하거나 다른 후보까지 포함한 범위가 지나치게 넓으면 원을 그리지 않습니다.
4. 점선 반경은 비슷한 오차를 내는 격자와 측정 해상도를 고려해 100~500m 범위로 표시합니다. 통계적 신뢰구간이나 정확도 보장이 아닙니다. [NR의 getTimingAdvanceMicros](https://developer.android.com/reference/android/telephony/CellSignalStrengthNr#getTimingAdvanceMicros())는 이름과 달리 규격의 명령 인덱스이므로 마이크로초나 LTE 거리로 바꾸지 않습니다. 신호 세기만으로 거리를 추정하지도 않습니다.

표시 조건은 앱의 보수적인 경험값입니다. 실제 안테나 위치를 알고 수집한 국내 실측 자료로 오차를 검증하지는 못했습니다. [측정 켜기와 표본 읽기](GUIDE.md#셀-신호와-lte-기지국-후보)

## 데이터 재연결과 비행기 모드가 다른 이유

기본 방식인 **데이터 재연결**은 Shizuku를 통해 해당 SIM의 사용자 데이터 설정을 껐다 켭니다. [안드로이드 데이터 연결 제어 API](https://developer.android.com/reference/android/telephony/TelephonyManager#setDataEnabledForReason(int,%20boolean))는 사용자의 데이터 연결을 제어합니다. 이 조작만으로 휴대전화가 LTE 등록을 해제하거나 다른 셀에 등록하도록 강제할 수 없습니다.

비행기 모드는 [셀룰러 무선 기능의 상태](https://developer.android.com/reference/android/provider/Settings.Global#AIRPLANE_MODE_RADIOS)까지 바꿀 수 있습니다. 해제한 뒤 단말이 망을 다시 선택하는 과정에서 NR을 선택할 기회가 생깁니다. NR의 셀 선택 절차에는 [저장된 정보를 이용하는 방법과 초기 선택](https://www.etsi.org/deliver/etsi_ts/138300_138399/138304/18.05.00_60/ts_138304v180500p.pdf#page=21)이 모두 있습니다. 매번 저장 정보가 지워지거나 SA가 우선 선택된다고 단정할 수 없습니다.

### 상태별로 달라지는 망 선택

- **LTE 연결 중**에는 다른 무선 방식으로 핸드오버할 때 망이 전환 준비와 실행을 제어합니다. `RRC CONNECTED` 상태가 이어질 때에는 유휴 상태의 재선택 규칙만으로 설명하기 어렵습니다. [3GPP TS 36.300 10.2.2절](https://www.etsi.org/deliver/etsi_ts/136300_136399/136300/18.02.00_60/ts_136300v180200p.pdf#page=171)
- **LTE 유휴 상태**에서는 NR 주파수의 재선택 우선순위, 신호 품질·세기 조건과 조건이 유지된 시간 등이 영향을 줍니다. LTE의 SIB24에는 NR 재선택 관련 정보가 담길 수 있습니다. [3GPP TS 36.304 5.2.4절](https://www.etsi.org/deliver/etsi_ts/136300_136399/136304/17.06.00_60/ts_136304v170600p.pdf#page=32) · [SIB24 구성 예](https://www.etsi.org/deliver/etsi_ts/136500_136599/136508/18.04.00_60/ts_136508v180400p.pdf#page=199)
- **망 등록 확인**에는 SA 표시가 나온 시각과 등록이 완료된 시각을 구분합니다. [3GPP TS 24.501](https://www.etsi.org/deliver/etsi_ts/124500_124599/124501/17.13.00_60/ts_124501v171300p.pdf#page=131)은 등록 요청을 시작한 상태와 이미 등록한 상태를 구분합니다. 앱은 모뎀의 5GMM 메시지나 사업자의 셀별 정책을 읽지 않습니다.

## 비행기 모드를 쓰지 않고 데이터 SIM을 다시 등록하는 방법

v1.2.0의 **무선 재시작**은 [Shizuku UserService](https://github.com/RikkaApps/Shizuku-API)를 통해 안드로이드 전화 서비스에 특정 회선의 무선 전원을 껐다 켜도록 요청합니다. [AOSP Android 17의 해당 구현](https://android.googlesource.com/platform/packages/services/Telephony/+/refs/heads/android17-release/src/com/android/phone/PhoneInterfaceManager.java#2923)은 `setRadioForSubscriber`에 넘긴 회선 ID로 전화 객체를 선택합니다. [전원 상태 조회](https://android.googlesource.com/platform/packages/services/Telephony/+/refs/heads/android17-release/src/com/android/phone/PhoneInterfaceManager.java#9331)는 회선 ID 대신 논리 슬롯 번호를 받습니다. 앱은 두 값을 구분합니다.

이 기능은 비공개 인터페이스에 의존합니다. 제조사나 OS 버전에 따라 호출이 거부되거나 보조 SIM의 수신도 끊길 수 있습니다. 앱은 [여러 전화 객체의 전원을 함께 바꾸는 경로](https://android.googlesource.com/platform/packages/services/Telephony/+/refs/heads/android17-release/src/com/android/phone/PhoneInterfaceManager.java#3042)를 쓰지 않습니다. 회선별 제어가 막혀도 비행기 모드, 전체 모뎀 재시작, SIM 비활성화, 밴드 고정으로 대체하지 않습니다.

1. **실행 전**에는 기본 데이터 SIM과 실제 데이터 SIM이 일치해야 합니다. [활성 회선 목록](https://developer.android.com/reference/android/telephony/SubscriptionManager#getCompleteActiveSubscriptionInfoList())에서 회선과 슬롯 조합을 확인합니다. 대상 회선의 데이터 등록과 각 보조 회선의 셀룰러 등록, 통화 상태, 비행기 모드와 인터넷 경로를 확인합니다. 전원을 끄기 직전에도 앱에서 조건을 다시 읽습니다.
2. **꺼짐 확인**에는 최대 20초를 둡니다. 무선 전원이 꺼지고 [서비스 상태](https://developer.android.com/reference/android/telephony/ServiceState#STATE_POWER_OFF)가 전원 꺼짐이며 셀룰러 패킷 등록이 사라져야 합니다. 정상이라면 약 1.3초 더 기다립니다. 보조 회선의 등록에 이상이 감지되면 즉시 원래 회선의 전원을 켜도록 요청하고 지연된 꺼짐도 확인합니다.
3. **복구**는 처음 선택한 회선과 슬롯만 대상으로 전원 켜기를 최대 3번 시도합니다. 비행기 모드가 켜지거나 슬롯이 바뀌면 전원을 제어하지 않습니다. 원래 회선의 전원 켜짐, 패킷 등록, 데이터 활성화와 연결을 확인합니다. 결과가 불확실하면 후속 시도를 막고 [회선 복구 안내](GUIDE.md#무선-재시작-시험과-회선-복구)를 표시합니다.
4. **SA 관측**은 재등록 확인 후 최대 90초입니다. LTE로 재등록된 경우도 구분해서 표시합니다. 기기가 보고하는 상태만 확인할 수 있어 통신사 코어망의 실제 가입자 등록 해제 메시지나 다른 SIM의 모든 순간적인 수신 중단을 확인할 수는 없습니다.

## 비행기 모드를 별도로 선택했을 때

v1.4.0의 비행기 모드 방식은 Shizuku에서 [Android 연결 서비스의 비행기 모드 명령](https://android.googlesource.com/platform/packages/modules/Connectivity/+/182e4eb5e43b7925233bc07ed800f58b6e5e6766/service/src/com/android/server/ConnectivityService.java#12336)을 이용합니다. 제조사에서 막을 수 있는 기능입니다. 기기가 보고한 데이터 SIM과 활성 SIM·슬롯 구성, 셀룰러 망 등록, 통화·로밍 여부를 확인합니다. 전환 직전 앱에서 보호 조건을 다시 확인합니다. 이미 비행기 모드가 켜져 있거나 상태를 확인할 수 없으면 시작하지 않습니다.

한 프로세스가 켜기와 해제를 함께 담당합니다. 켜짐을 확인하면 약 3초 뒤 해제하고, 해제가 확인되지 않으면 최대 세 번 해제를 요청합니다. 모든 활성 SIM의 등록과 주 데이터 연결을 최대 약 30초 동안 확인합니다. 전화·문자 수신은 직접 점검해야 합니다. 앱·Shizuku·시스템 중단이나 제조사 동작으로 복구가 지연되거나 실패할 수 있습니다. [사용자 확인과 복구 절차](GUIDE.md#비행기-모드-시험과-복구)

## Android 16 에뮬레이터 비교 실험

LTE로 고정한 전용 시험 단말에서 **데이터 연결**, **셀룰러 무선 전원**, **패킷 망 등록**을 별도로 읽었습니다. 실제 통신사에서 SA가 잡힐 확률을 측정하는 실험은 아닙니다.

| 조작 | 데이터 연결 | 무선 전원 | 패킷 망 등록 |
| --- | --- | --- | --- |
| 시작 | 연결 | 켜짐 | LTE · HOME |
| 데이터만 끄기 | 끊김 | 켜짐 | LTE · HOME |
| 데이터 다시 켜기 | 연결 | 켜짐 | LTE · HOME |
| 비행기 모드 켜기 | 끊김 | 꺼짐 | UNKNOWN |
| 비행기 모드 해제 | 연결 | 켜짐 | LTE · HOME |

다른 실험에서 데이터를 끈 뒤 1·5·15·30초에 확인했을 때 모두 LTE 등록이 유지됐습니다. **연결을 끊는 시간을 늘리는 것과 무선 전원을 바꾸는 것은 다른 동작**입니다. [안드로이드 연결 상태 값](https://developer.android.com/reference/android/telephony/TelephonyManager#DATA_DISCONNECTED)과 [AOSP 무선 전원 값](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-release/telephony/java/android/telephony/TelephonyManager.java#11771)을 참고하세요.

### v1.2.0의 단계별 재연결 시험

Android 16 단일 SIM 에뮬레이터에서 LTE에 등록한 뒤 시험 모뎀에 NR을 다시 허용했습니다. 등록을 유지하는 동안 LTE에 머물고 무선 전원을 다시 켜면 NR을 선택하는 조건입니다. 앱에는 모뎀의 허용 망 유형을 변경하는 기능이 없습니다.

수동 무선 재시작 시험으로 망 재등록을 확인한 뒤 **단계별 재연결**, **자동 재연결**, **처음부터 NSA·LTE여도 시도**를 켰습니다. 수동 시험에 따른 30분 제한을 그대로 적용했습니다. 아래는 앱의 첫 예고부터 단말 상태를 관측한 시각입니다.

| 첫 예고 이후 | 관측한 동작과 단말 상태 |
| --- | --- |
| 0초 | 데이터 재연결 예고. LTE 등록, 모바일 데이터 켜짐 |
| 약 16초 | 모바일 데이터 꺼짐. 무선 전원은 켜져 있고 LTE 패킷 등록 유지 |
| 약 18초 | 데이터 연결 복구. LTE에서 90초간 SA 관측 시작 |
| 약 108초 | 여전히 LTE. 2단계 무선 재시작을 15초 전에 예고 |
| 약 124초 | 무선 전원과 서비스 상태 모두 `POWER_OFF`, 패킷 등록 `UNKNOWN` |
| 약 125~127초 | 무선 전원 켜짐 → 망 검색 → NR 등록 `HOME` → 데이터 연결 복구 |

두 단계 내내 관측한 비행기 모드 값은 0이었습니다. 무선 재시작 중에는 모바일 데이터 설정도 켜져 있었습니다. 통계에 자동 시도 2회, 수동 시험 1회, 데이터 재연결 뒤 SA 0회, 무선 재시작 뒤 SA 2회가 기록됐습니다. 이 시험으로 실제 통신망의 재선택 확률이나 보조 SIM 수신 유지를 판단할 수 없습니다.

## 같은 장소에서 원인을 좁히는 방법

통화나 핫스팟, 중요한 전송이 없는 상황에서만 비교하세요. 비행기 모드는 두 SIM 모두에 영향을 줍니다. 자동 재연결을 끄고 시험하세요.

1. 같은 위치, 같은 기본 데이터 SIM, 같은 네트워크 설정에서 비교합니다. 수동으로 비교할 때는 앱의 자동 재연결을 꺼서 두 시도가 섞이지 않게 합니다.
2. **그대로 대기**, **데이터만 재연결**, **무선 재시작**, **직접 비행기 모드를 켰다 끄기**를 별개로 비교합니다. 비슷한 LTE 상태가 다시 발생했을 때 각각 90초간 관찰합니다. 한 방법을 시험하는 도중 다른 방법을 적용했다면 첫 결과를 미확인으로 둡니다.
3. 조작 시각, 앱의 모드·경로·밴드, 가능한 경우 `RRC`와 `SCG` 상태, NR 밴드 유무, SA가 처음 관측된 시각과 90초 뒤 상태만 기록합니다. 유휴 상태 비교 중 속도 측정이나 반복 통신은 피합니다. VPN이 있다는 사실만으로 트래픽이 계속 발생한다고 판단하지 않습니다.
4. 이동 여부를 분리합니다. 이동한 경우 망 선택 조건이 달라져 재연결의 영향을 판단하기 어렵습니다. 통신사 측의 실제 우선순위나 핸드오버 사유를 확정하려면 별도 망 진단이 필요합니다.

앱의 자동 시도 조건은 허용한 SIM에서 NSA·LTE가 지속된 시간과 보호 조건입니다. 주변 n밴드가 보이는 것만으로 자동 시도하지 않습니다. 기본적으로 이전 SA 이탈이 필요하며, 시작부터 LTE·NSA인 경우를 포함하려면 별도 옵션을 켭니다. [세부 설정](GUIDE.md#재연결이-안-될-때)

**개인정보 보호**를 위해 원본 서비스 화면이나 전체 시스템 로그를 공개 이슈에 올리지 마세요. 전화번호, IMEI, 임시 가입자 식별자, 기지국 ID, IP 주소, 무선 디버깅 코드와 다른 앱의 알림이 노출될 수 있습니다.
