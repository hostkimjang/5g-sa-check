# 5G SA 체크

**상단바에서 SA · NSA · LTE를 확인하고, 5G SA를 벗어난 뒤 얼마나 지나서 돌아왔는지 기록하는 안드로이드 앱입니다.** 듀얼 SIM에서는 현재 데이터를 쓰는 회선을 따라갑니다.

[**v1.1.0 APK 다운로드**](https://github.com/hostkimjang/5g-sa-check/releases/download/v1.1.0/5G-SA-Check-1.1.0.apk) · [최신 버전과 변경 내역](https://github.com/hostkimjang/5g-sa-check/releases/latest) · [사용 안내](docs/GUIDE.md) · [빌드와 검증](docs/BUILD.md)

Android 12 이상 · 전화 기능이 있는 기기 · 한국어 · 인터넷 권한 없음

<p align="center">
  <img src="docs/screens/status.png" width="25%" alt="상단바에 SA가 표시되고 현재 밴드 n41과 오늘의 SA 비율이 보이는 화면">
  <img src="docs/screens/statistics.png" width="41%" alt="넓은 화면의 다크 모드 통계. LTE 기반 시간, 밴드별 시간, SA 이탈과 복귀 기록">
  <img src="docs/screens/notification.png" width="25%" alt="네트워크 모드 SA 알림과 데이터 설정, 감지 중지 버튼">
</p>

화면은 에뮬레이터에서 촬영했습니다. 통신사 이름, 밴드, 전환 시간은 테스트 환경의 예시입니다.

## 시작하기

1. [Releases](https://github.com/hostkimjang/5g-sa-check/releases/latest)에서 `.apk` 파일을 내려받아 설치합니다. 기존 공개판을 업데이트할 때는 앱을 지우지 말고 **감지 중지** 후 설치하세요.
2. **실시간 감지 시작**을 누르고 전화 권한과 알림 권한을 허용합니다. 기본 감지와 통계에는 Shizuku나 위치 권한이 필요하지 않습니다.
3. 상단바에서 모드를 확인합니다. 알림창을 내리면 데이터 SIM과 판정 근거가 보입니다. **데이터 설정**을 누르면 시스템 인터넷 패널을 열 수 있습니다.
4. **통계**에서 오늘·7일·30일과 회선을 선택합니다. 밴드까지 보려면 **설정 → 주파수 밴드 → 밴드 기록**을 켜세요. 이때만 정확한 위치 권한이 필요합니다.

> 다른 키로 서명한 개인 빌드가 이미 설치돼 있다면 공개 APK를 바로 덮어쓸 수 없습니다. 앱을 삭제하면 통계도 사라지므로 기존 서명을 확인하세요. [서명과 업데이트 안내](docs/BUILD.md#업데이트와-서명)

## NSA 시간은 어디에 들어가나요?

NSA는 LTE를 기반으로 5G NR을 함께 쓸 수 있는 방식입니다. **LTE 기반** 합계 아래에 **NSA 추정**과 **LTE 표시**를 나눠 보여줍니다. 예를 들어 NSA 10분과 LTE 20분이면 LTE 기반은 30분입니다. 합계를 다시 더하지 않습니다.

| 상단바 | 앱의 판정 기준 |
| --- | --- |
| **SA** | 현재 데이터 망 유형이 NR입니다. |
| **NSA** | LTE에 등록돼 있고 안드로이드가 5G 표시를 보고합니다. 실제 5G 보조 연결은 추정입니다. |
| **LTE** | LTE에 등록돼 있고 안드로이드의 5G 표시가 없습니다. |
| **?** · 일시정지 | 망 전환 중이거나 회선을 확인할 수 없습니다. 모바일 데이터가 꺼지거나 비행기 모드가 되면 측정을 쉽니다. |

통신사의 [5G 표시 조건](https://source.android.com/docs/core/connect/5g-nsa)에 따라 아이콘과 실제 무선 연결이 다를 수 있습니다. SA 표시만으로 네트워크 슬라이싱이나 우선순위 부스터 적용 여부를 알 수 없습니다.

## LTE나 NSA에 계속 머무를 때

- **기본 동작**은 대기 시간이 지나면 한 번 알리는 것입니다. 자동 재연결은 꺼져 있습니다.
- **재연결**을 누르면 [Shizuku](https://shizuku.rikka.app/guide/setup/) 권한으로 확인한 회선의 데이터를 잠시 껐다 켭니다. 이후 90초 동안 SA가 관측되는지 확인합니다. 망 선택은 기기와 통신사에 달려 있습니다.
- **설정 → 재연결 진단**에서 데이터를 끄지 않고 Shizuku 호출, 전화 상태 변경 권한, 데이터 SIM과 연결 경로를 확인할 수 있습니다.
- **VPN 사용 중 재연결 허용**은 기본값이 꺼짐입니다. 켜면 모바일 데이터 위에서 동작하는 VPN에도 적용됩니다. Wi-Fi·복수 경로·유선 연결에서는 보류하며, VPN의 실제 경로가 보이지 않을 때는 수동 확인만 가능합니다.

**재연결 중에는 VPN, 게임, 다운로드, 핫스팟이 끊길 수 있습니다.** 자동 재연결을 켜면 15초 전에 알립니다. 알림을 눌러 건너뛸 수 있습니다. [자동 재연결 조건과 문제 해결](docs/GUIDE.md#재연결이-안-될-때)

<p align="center">
  <img src="docs/screens/lte.png" width="31%" alt="LTE B42에 머문 시간과 재연결 버튼">
  <img src="docs/screens/band-history.png" width="31%" alt="B42에서 n41로 변경된 시각과 회선별 이력">
  <img src="docs/screens/settings.png" width="31%" alt="밴드 기록과 VPN 재연결 허용 옵션을 켠 예시">
</p>

## 기록과 개인정보

기기에 최근 30일의 회선별 모드, 전환 시각, 재연결 결과와 선택한 밴드 기록을 저장합니다. 좌표, 기지국 ID, 전화번호와 통화 내역은 저장하지 않습니다. **설정 → 통계 및 기록 삭제**로 지울 수 있습니다. 인터넷 권한과 백그라운드 위치 권한을 요청하지 않습니다.

[밴드와 통계 읽는 법](docs/GUIDE.md#주파수-밴드) · [빌드와 테스트 범위](docs/BUILD.md) · [외부 라이브러리 고지](THIRD_PARTY_NOTICES.md) · [문제 신고](https://github.com/hostkimjang/5g-sa-check/issues/new)
