# 외부 라이브러리 고지

배포용 런타임 의존성은 다음과 같습니다. 라이선스 원문은 저장소와 APK의 `assets/licenses/`에 포함합니다.

| 구성 요소 | 버전 | 라이선스 |
| --- | --- | --- |
| [Shizuku API, Provider, AIDL, Shared](https://github.com/RikkaApps/Shizuku-API) · Copyright (c) 2021 RikkaW | 13.1.5 | [MIT](app/src/main/assets/licenses/Shizuku-API-MIT.txt) |
| [Kotlin 표준 라이브러리](https://github.com/JetBrains/kotlin) | 2.2.10 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| [JetBrains Annotations](https://github.com/JetBrains/java-annotations) | 13.0 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| [AndroidX Annotation](https://developer.android.com/jetpack/androidx/releases/annotation) | 1.3.0 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |

[Gradle Wrapper](https://github.com/gradle/gradle) 9.2.1은 [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt)으로 배포되는 빌드 도구입니다. 테스트 의존성인 JUnit과 AndroidX Test Runner는 배포용 APK에 포함되지 않습니다.

[Shizuku 앱](https://shizuku.rikka.app/)은 사용자가 선택해 별도로 설치합니다. 이 저장소와 배포 APK에는 해당 앱을 재배포하지 않습니다. 위 라이선스는 각 외부 구성 요소에 적용됩니다.

## 도로 지도

앱의 도로 지도와 지도 화면 예시에 사용하는 지도 데이터는 © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright)이며 [ODbL](https://opendatacommons.org/licenses/odbl/)에 따라 제공됩니다. 화면에 표시할 표준 지도 조각을 [OpenStreetMap의 타일 이용 정책](https://operations.osmfoundation.org/policies/tiles/)에 맞춰 가져옵니다. 지도 조각을 APK에 포함하지 않습니다. 휴대폰에서 기록한 관측점은 앱에서 별도로 표시합니다.

## 국내 셀 자료

[OpenCellID](https://opencellid.org) 셀 자료와 API 조회 결과는 [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/)에 따라 제공됩니다. [출처 표시 안내](https://docs.opencellid.org/docs/attribution)를 참고하세요. 화면 예시의 셀 좌표에도 같은 출처와 조건이 적용됩니다.

- OpenCellID의 [국가별 월간 자료 사본](https://github.com/NorthveilSystems/treadstone-celldata/releases)에서 2026년 10~12월의 450.csv.gz와 [2024년 5월 전 세계 자료 보존본](https://archive.org/details/cell_towers.csv)을 사용했습니다.
- Mozilla Location Service의 [마지막 공개 자료 보존본](https://archive.org/details/MLS_Full_Cell_Export_Final)은 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/)으로 공개됐습니다. [Mozilla의 셀 자료 다운로드 안내 원본](https://github.com/mozilla/ichnaea/blob/main/ichnaea/content/templates/downloads.pt)을 참고하세요.
- [가공 스크립트](tools/prepare_cells.py)에서 MCC 450의 LTE·NR 셀을 골라 유효 범위를 확인하고, 같은 망 종류·사업자·지역 코드·셀 ID의 중복을 제거했습니다. 좌표는 소수점 여섯 자리, 갱신일은 일 단위로 저장하고 표본 수는 65,535건까지 표시합니다. [통합한 셀 자료](app/src/main/assets/kr-cells.bin)는 [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/)으로 배포합니다. 이 조건은 해당 데이터에 적용됩니다.

## 무선국 자료

한국방송통신전파진흥원(KCA)이 공공데이터포털에 공개한 2024년 8월 1일 자료입니다. 세 페이지 모두 이용허락범위가 ‘제한 없음’으로 표시되어 있습니다.

- [산악지역 무선국현황 · 국립공원](https://www.data.go.kr/data/15133028/fileData.do)
- [산악지역 무선국현황 · 도립공원](https://www.data.go.kr/data/15133036/fileData.do)
- [산악지역 기지국현황 · 군립공원](https://www.data.go.kr/data/15133040/fileData.do)

세 파일의 4G·5G 11,066행을 골라 주소를 제외하고, 위도와 경도를 소수점 6자리로 맞춰 같은 좌표를 합쳤습니다. [가공 스크립트](tools/prepare_kca.py)로 만든 [공원 자료](app/src/main/assets/kca-20240801.tsv)에는 좌표 4,797곳, 망 종류와 공원 이름만 들어 있습니다. 통신사별 셀 ID나 개별 시설 수를 제공하지 않습니다.

별도 조회 출처는 한국방송통신전파진흥원 [전파누리 산악지역 이동통신 API](https://spectrummap.kr/cop/bbs/selectBoardArticle.do?bbsId=BBSMSTR_000000000172&gubun=1&menuNo=300510&menuNo=300588&nttId=14341)입니다. 승인키와 조회 결과는 배포물에 포함하지 않습니다. 무선국과 관측 기록의 비교, 추정 범위는 앱에서 계산한 결과입니다.
