# 외부 라이브러리 고지

다음은 v1.1.0의 배포용 런타임 의존성입니다. 라이선스 원문은 저장소와 APK의 `assets/licenses/`에 포함합니다.

| 구성 요소 | 버전 | 라이선스 |
| --- | --- | --- |
| [Shizuku API, Provider, AIDL, Shared](https://github.com/RikkaApps/Shizuku-API) · Copyright (c) 2021 RikkaW | 13.1.5 | [MIT](app/src/main/assets/licenses/Shizuku-API-MIT.txt) |
| [Kotlin 표준 라이브러리](https://github.com/JetBrains/kotlin) | 2.2.10 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| [JetBrains Annotations](https://github.com/JetBrains/java-annotations) | 13.0 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| [AndroidX Annotation](https://developer.android.com/jetpack/androidx/releases/annotation) | 1.3.0 | [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |

[Gradle Wrapper](https://github.com/gradle/gradle) 9.2.1은 [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt)으로 배포되는 빌드 도구입니다. 테스트 의존성인 JUnit과 AndroidX Test Runner는 배포용 APK에 포함되지 않습니다.

[Shizuku 앱](https://shizuku.rikka.app/)은 사용자가 선택해 별도로 설치합니다. 이 저장소와 배포 APK에는 해당 앱을 재배포하지 않습니다. 위 라이선스는 각 외부 구성 요소에 적용됩니다.
