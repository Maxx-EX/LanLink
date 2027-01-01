# LanLink

**안드로이드 전용 LAN 파일 전송 앱. 서버 없음, 클라우드 없음, 계정 없음.**

Kotlin + C(NDK)로 작성했습니다. 데이터는 같은 Wi-Fi 안의 두 기기 사이를 직접 오가며 외부로 전송되지 않습니다.
받은 파일은 전부 SHA-256으로 검증하고, 값이 다르면 버립니다.

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [Русский](README.ru.md) · [Français](README.fr.md) · [Español](README.es.md)

## 다운로드

**https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk**

이 링크는 고정입니다. 배포할 때마다 같은 이름의 파일을 덮어쓰므로 항상 최신 버전을 가리킵니다.

- 지원: Android 7.0(API 24) 이상 / targetSdk 34
- ABI: arm64-v8a, armeabi-v7a, x86_64, x86
- 서명된 APK, 약 2 MB

## 기능

- 같은 Wi-Fi의 기기를 자동 검색(UDP 브로드캐스트, 2초 주기, 7초 타임아웃)
- 동영상·문서·압축 파일·앱 등 모든 형식 전송, 저장소 권한 불필요
- 텍스트 전송, 받는 쪽에서 한 번 눌러 복사
- 진행률·속도·남은 시간 표시, 작업별 취소
- **진짜 이어받기**: 끊겨도 정확한 바이트부터 계속, 처음부터 다시 받지 않습니다
- **네트워크 끊김에 강함**: 전송 중 Wi-Fi가 끊겨도 최대 10분·40회까지 기다렸다가 자동 재연결, 상대 IP가 바뀌어도 추적
- 수동 시작: 자동 시작을 끄고 필요할 때 직접 수신 서비스를 켤 수 있습니다
- 다른 서브넷: 브로드캐스트가 닿지 않으면 IP를 직접 입력해 연결
- **내장 다운로더**: HTTP Range 기반 1/4/8/16 스레드 분할 다운로드, 이어받기 지원
- 받은 파일 열기·공유·삭제, **시스템 다운로드 폴더로 내보내기**(갤러리·WPS에서 바로 보임)
- 리퀴드 글래스 UI. 흐림은 자체 C 커널이 계산하므로 **Android 7/8/9에서도 진짜 흐림**
- 진단 로그 화면(오류·크래시 스택 저장 및 공유)

## 빌드

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

AGP 8.4.2 / Kotlin 1.9.24 / Gradle 8.7 / JDK 17 / NDK 26.3, 외부 라이브러리 없음.

## 라이선스

MIT
