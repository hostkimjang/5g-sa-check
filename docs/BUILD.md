# 빌드와 검증

[사용 안내](GUIDE.md) · [안정판](https://github.com/hostkimjang/5g-sa-check/releases/latest) · [v1.4.0 시험판](https://github.com/hostkimjang/5g-sa-check/releases/tag/v1.4.0)

## 개발 환경

| 항목 | 버전 |
| --- | --- |
| JDK | 17 |
| Android SDK | Platform 36, Build Tools 36.0.0 |
| Gradle / Android Gradle Plugin | 9.2.1 / 9.0.1 |
| Android | 최소 API 31, 대상 API 36 |
| 앱 ID | `kr.sacheck.android` |
| Shizuku API / Provider | 13.1.5 |

JDK와 Android SDK를 설정한 뒤 저장소 루트에서 실행합니다. Android Studio에서도 열 수 있습니다. macOS·Linux에서는 `.\gradlew.bat` 대신 `./gradlew`를 사용합니다.

```powershell
.\gradlew.bat assembleLocal assembleRelease testDebugUnitTest lintLocal lintRelease
```

- `app/build/outputs/apk/local/app-local.apk`는 디버깅을 끄고 개발 환경의 Android 디버그 인증서로 서명한 개인 설치본입니다.
- `app/build/outputs/apk/release/app-release-unsigned.apk`는 서명 전 파일입니다. 배포 시에는 [apksigner](https://developer.android.com/tools/apksigner)로 서명하고 서명과 정렬을 확인합니다. 배포용 개인 키와 암호는 이 저장소에 포함하지 않습니다.
- `app/build/test-results/testDebugUnitTest/`에 단위 테스트 결과가, `app/build/reports/lint-results-release.html`에 Lint 결과가 생성됩니다.

## 업데이트와 서명

공개 배포판은 v1.1.0부터 전용 서명을 사용합니다. 직접 빌드한 APK의 인증서는 일반적으로 다릅니다. 기존 앱을 삭제하면 내부 기록도 사라집니다. [앱 서명과 업데이트](https://developer.android.com/studio/publish/app-signing)를 확인한 뒤 같은 배포 경로에서 받은 업데이트를 사용하세요.

공개판 서명 인증서의 SHA-256 지문은 아래와 같습니다. 인증서 지문은 버전별 **파일** 해시와 다릅니다.

```text
5ad9f0f9211da7a9911babf918a85d0e025ebb59c87bc8ef7fbe2555c3b07444
```

같은 [릴리스](https://github.com/hostkimjang/5g-sa-check/releases)에서 APK와 `SHA256SUMS.txt`를 같은 폴더에 받은 뒤 PowerShell에서 실행합니다. 아래 예시는 v1.4.0 시험판입니다. 인증서와 정렬 검증에는 Android SDK Build Tools가 필요합니다. 시험판도 공개 배포 키를 쓰며 버전 코드가 증가합니다. 이전 버전 APK를 바로 덮어써서 되돌리기는 어렵습니다.

```powershell
$apk = '.\5G-SA-Check-1.4.0.apk'
$expected = ((Get-Content -LiteralPath .\SHA256SUMS.txt -First 1) -split '\s+')[0]
if ((Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash -ne $expected) { throw '파일 해시 불일치' }
$tools = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
& "$tools\apksigner.bat" verify --verbose --print-certs $apk
if ($LASTEXITCODE -ne 0) { throw '서명 검증 실패' }
& "$tools\zipalign.exe" -c -P 16 4 $apk
if ($LASTEXITCODE -ne 0) { throw '정렬 검증 실패' }
```

서명 결과의 `certificate SHA-256 digest`를 위 지문과 대조하세요.

## 기기 테스트

테스트 전용 에뮬레이터에서 실행합니다. 디버그 앱은 공개판과 앱 ID가 같고 서명이 다릅니다. 기존 사용 기록이 있는 휴대폰에서는 실행하지 마세요. 다음 예시는 Android 13 이상 에뮬레이터 한 대가 연결된 경우입니다.

```powershell
.\gradlew.bat assembleDebug assembleDebugAndroidTest
adb -e install -r .\app\build\outputs\apk\debug\app-debug.apk
adb -e install -r -t .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -e shell pm grant kr.sacheck.android android.permission.POST_NOTIFICATIONS
adb -e shell am instrument -w -e previewNsa true kr.sacheck.android.test/androidx.test.runner.AndroidJUnitRunner
```

`previewNsa`는 테스트 APK에서 제공하는 모의 입력입니다. NSA 알림을 잠시 띄운 다음 지우며 통계에 쓰지 않습니다. Android 12에서는 알림 권한 부여 명령을 생략합니다. VPN 테스트는 `NetworkRequest`의 전송 유형 조합으로 분기 조건을 확인합니다. 실제 VPN 터널이나 망 설정을 만들지 않습니다.

## v1.4.0 시험판 확인 범위

- 단위 테스트 89개, Android 16(API 36) 에뮬레이터 계측 테스트 16개를 통과했습니다. Debug·Local·Release 빌드에 성공했고 Lint는 각각 오류 0개, 기존 경고 6개입니다.
- v1.3.0에서 단계별 재연결과 무선 시험 미완료 상태를 재현했습니다. v1.4.0에서는 데이터만 허용하는 경로와 취소 시 기존 설정 유지, 방식별 시험 분리, SIM·슬롯 구성 변경과 실행 중 보호 조건을 확인했습니다.
- 단일 SIM 에뮬레이터와 Shizuku 13.6.0에서 비행기 모드 수동 시험, 별도 허용 후 자동 실행, 15초 예고 중 취소를 확인했습니다. 실제 시스템 설정은 자동 시험 때 꺼짐 → 켜짐 → 약 3.3초 후 꺼짐 순으로 바뀌고 데이터가 다시 연결됐습니다. 별도 수동 시험에서 켜진 순간 앱을 강제 종료한 뒤에도 모드가 해제됐습니다. 다시 실행하면 수신 확인 안내가 남고 자동 허용과 비행기 모드 시험 이력은 무효가 됐습니다.
- DB 버전 3에서 4로 올리며 이동 측정 전용 `survey` 테이블과 인덱스를 추가했습니다. 기존 관측점을 유지하고 회선·주 셀·채널·망 종류·조회일이 맞는 값만 읽는지 검사했습니다. 셀·위치 기록만 삭제했을 때 시험용 신호 31건과 관측점 8건이 사라지고 기존 통계 구간 27건과 이벤트 39건은 남았습니다.
- 에뮬레이터에서 LTE B42 신호와 모의 위치를 함께 기록했습니다. TA가 없어 기지국 후보는 표시되지 않았습니다. 별도의 모의 LTE B3 기록 12곳에서 반경 약 125m의 후보 원을, 같은 경로의 모의 NR n78 기록에서는 신호 세기만 확인했습니다. 고정점·직선 경로·모순된 값·늦게 온 측정값·보조 셀 등은 단위 테스트에 포함했습니다. 모의 기록은 배포 APK에 들어 있지 않습니다.
- 접은 화면과 펼친 화면에 가까운 두 너비에서 지도·표본 선택을 확인했습니다. 외부 브라우저로 전달된 전파누리 주소에는 메뉴 번호만 있었습니다.
- **미검증 범위**에 국내 통신망에서의 SA 복귀 효과, 갤럭시 Z 폴드7 One UI 9의 명령 지원 여부와 듀얼 SIM 동시 수신 복구, 실제 기지국과 추정 영역의 오차가 포함됩니다. 에뮬레이터 수치는 해당 실기기의 성공률이나 위치 정확도를 뜻하지 않습니다.

## v1.3.0 시험판 확인 범위

- 단위 테스트 73개와 Android 16(API 36) 에뮬레이터 테스트 13개를 통과했습니다. 간격 경계, 잘못된 입력, 한도 변경, 자정 이후 횟수, 2단계 실행 조건, 셀·채널 구분, 주파수 환산, 위치 유효성, 시간대와 지도 좌표 변환을 검사했습니다. Debug·Local·Release Lint는 각각 오류 0개, 기존 경고 6개입니다.
- Shizuku를 연결한 단일 SIM 에뮬레이터에서 간격 7분과 하루 5회를 직접 입력하고 앱을 다시 열어 설정이 유지되는지 확인했습니다. 첫 자동 재연결 뒤 한도를 1회로 낮췄을 때는 다음 SA 이탈에서 시도하지 않았습니다. 한도를 5회로 높여도 간격 5분이 남아 있을 때는 보류했고, 간격을 1분으로 줄이자 예고 뒤 두 번째 데이터 재연결을 실행했습니다. 두 시도 모두 모바일 데이터가 꺼졌다가 다시 켜졌습니다.
- 좁은 화면과 넓은 화면에서 최근 기록 미리보기, 페이지 이동, 닫기, 7일·회선 필터와 다크 모드 표시를 확인했습니다. 단위 테스트에서 선택한 SIM의 자동 시도 100건과 밴드 변경 41건을 각각 집계해 목록 한도 40건이 총횟수에 영향을 주지 않는지 확인했습니다.
- Android 16 에뮬레이터에서 LTE B42, SA n41과 모의 GPS 위치를 수신하고 앱에 도로 지도가 표시되는지 확인했습니다. 위치 기록만 끄면 위치 요청은 해제되고 셀과 채널은 유지됐습니다. 셀·위치 삭제로 해당 기록과 지도 캐시를 지운 뒤 기존 모드 기록 9개가 남는지 확인했습니다.
- 화면 확인용 모의 관측 16건에서 셀 변경 12회, 채널 변경 10회, 밴드 변경 11회, 위치 15건을 확인했습니다. 같은 좌표의 앞뒤 기록, 같은 채널에서 셀만 바뀐 기록, 같은 셀에서 보조 밴드가 바뀐 기록을 비교했습니다. 네트워크가 끊겨도 관측 정보가 남고 재연결 후 배경 지도 로드를 재시도할 수 있었습니다. 모의 관측점은 공개 APK의 초기 데이터에 포함되지 않습니다.
- DB 버전 2에서 3으로 올리며 `observations` 테이블과 시간 인덱스를 추가했습니다. 기존 `events`와 `spans`는 그대로 유지합니다. 지도 핀은 같은 시각과 회선의 위치가 있는 밴드 변경에만 표시합니다. 기존 밴드 설정으로 새 셀·위치 기록이 켜지지 않는지, 같은 날 201번째 지점도 올바른 묶음으로 여는지 검사했습니다.
- 실제 폴드7, One UI 9, 국내 통신사망과 듀얼 SIM 환경은 검증하지 않았습니다. 통신망의 SA 선택 여부는 에뮬레이터 시험에서 판단할 수 없습니다.

## v1.2.0 시험판 확인 범위

- 단위 테스트 57개와 Android 16(API 36) 기기 테스트 10개를 통과했습니다. 회선 ID와 슬롯이 다른 경우, 구성이 바뀐 경우, 보조 회선 등록 이상, 무선 전원 꺼짐 지연, 복구 재시도와 잠금, 2단계 조건, 통계 분리, 알림 취소 동작을 확인했습니다. 듀얼 SIM 관련 분기는 모의 입력으로 검사했습니다.
- Local과 Release Lint는 각각 오류 0개, 경고 6개입니다. 비공개 API 접근 5개(기존 전화 서비스 초기화 2개, 회선별 무선 제어 3개), 전화 기능 필수 지정 1개입니다. 비공개 API를 제조사가 제한할 수 있습니다.
- [단일 SIM 시험 환경](NETWORK.md#android-16-에뮬레이터-비교-실험)에서 Shizuku를 연결하고 실제 앱의 진단, 수동 시험 전 자동 허용 제한, 무선 재시작, 망 재등록과 통계 표시를 확인했습니다. 자동 단계별 재연결은 30분 제한, 각 15초 예고, 90초 관측을 생략하지 않고 실행했습니다. 이 과정에서 데이터 재연결 후 LTE 유지와 무선 재시작 후 SA 등록을 확인했습니다.
- 폴드7 및 One UI 9, 국내 통신사망, 보조 SIM 통화·문자 수신, 실제 VPN 터널, 통신사 전산망의 등록 해제는 검증하지 않았습니다. 수동 시험으로 회선과 수신 상태를 먼저 확인하세요.

## v1.1.1 확인 범위

- 단위 테스트 41개와 Android 16(API 36) 기기 테스트 8개를 통과했습니다. 두 빌드 유형의 Lint는 각각 오류 0개, 기존 경고 3개입니다.
- 1.1.0에서 데이터 재연결 뒤 외부에서 비행기 모드를 켰다 끄면 SA 관측이 데이터 재연결 결과로 남는 문제를 재현했습니다. 기록을 유지한 채 업데이트하고 같은 실험을 반복해 데이터 재연결 뒤 SA 0회, 비행기 모드로 확인 중단 2회, 해제 뒤 SA 2회를 확인했습니다. SA 망 유형은 시험 모뎀으로 지정했습니다.
- 90초 동안 LTE를 유지한 시험에서 안내 알림과 설정 바로가기를 확인했습니다. 설정을 열어도 비행기 모드는 꺼져 있었고 데이터는 켜져 있었습니다.
- 재연결 진단에서 접속 밴드, 자동 시도 설정과 Shizuku 권한을 확인했습니다. [데이터만 끈 경우와 비행기 모드의 시험 결과](NETWORK.md)를 별도로 정리했습니다.

## v1.1.0 확인 범위

- 단위 테스트 36개와 Android 16(API 36) 에뮬레이터의 기기 테스트 6개가 통과했습니다. 회선 전환, 보호 조건, 재연결 실패 시 복원, 이탈·복귀 시간, 밴드 변경, 날짜 경계와 알림을 포함합니다.
- 기존 1.0.0 설치본의 통계와 대기 시간 설정을 유지한 채 서명 전환용 업데이트를 적용하고 공개판으로 재설치했습니다. 새로 설치한 공개판에서는 밴드 기록, VPN 허용, 자동 재연결, 재부팅 후 재개가 모두 꺼져 있었습니다. 위치 권한을 거절한 뒤에도 기본 감지와 통계가 유지됐습니다.
- 에뮬레이터에서 LTE B42와 NR n41의 변경·집계, 넓은 화면과 좁은 화면, 다크 모드, Shizuku 권한 진단, 수동·자동 재연결 시 데이터 꺼짐과 복구, 15초 예고, 결과 기록을 확인했습니다. SA 복귀 기록을 확인할 때는 테스트 모뎀의 망 유형을 직접 바꿨습니다.
- 공개 APK 서명과 정렬을 확인했습니다. Android Lint는 개인용과 공개용 각각 오류 0개, 경고 3개입니다. Shizuku 프로세스에서 전화 서비스를 초기화할 때 쓰는 비공개 API 접근 2건과 전화 하드웨어 필수 선언 1건입니다. 제조사에 따라 전화 서비스를 사용할 수 없으면 데이터 설정 바로가기를 이용하세요.
- 실제 VPN 터널, 실제 NSA 접속, 두 SIM의 실망 전환, 갤럭시 Z 폴드7의 One UI 9와 국내 이동통신 3사의 SA 복귀 동작은 이 버전의 에뮬레이터 검증 범위 밖입니다. 시험 수치로 통신사별 복귀 성공률을 추정할 수 없습니다.
