# 빌드와 검증

[사용 안내](GUIDE.md) · [공개 APK](https://github.com/hostkimjang/5g-sa-check/releases/latest)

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

[릴리스](https://github.com/hostkimjang/5g-sa-check/releases/latest)에서 APK와 `SHA256SUMS.txt`를 같은 폴더에 받은 뒤 PowerShell에서 실행합니다. 인증서와 정렬 검증에는 Android SDK Build Tools가 필요합니다.

```powershell
$apk = '.\5G-SA-Check-1.1.1.apk'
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
