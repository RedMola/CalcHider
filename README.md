# CalcHider

계산기로 위장한 안드로이드용 미디어 보관함 앱입니다. 계산기 화면에서 PIN을 입력하고 `=`를 누르면 숨긴 사진과 동영상을 볼 수 있습니다.

## 기능

- **계산기 위장**: 사칙연산, 퍼센트, 부호 변경, 미리보기, 결과 이어서 계산
- **숨긴 보관함 열기**: PIN(기본값 `1234`)을 누른 뒤 `=` 입력
  - 예: `1234` → `=`
- **미디어 추가**: 시스템 사진 선택기로 사진과 동영상을 여러 개 선택해 가져오기
- **암호화 저장**: 가져온 파일과 썸네일, 목록은 AES-256-GCM으로 암호화해 앱 전용 저장소에 보관
  - 암호화 키는 Android Keystore에 저장
  - PIN은 PBKDF2-HMAC-SHA256 해시로 저장
- **보기**: 사진 확대/축소(핀치, 더블 탭), 동영상 재생
- **삭제 및 내보내기**: 보관함에서 삭제하거나 갤러리로 다시 내보내기
- **자동 잠금**: 앱이 백그라운드로 가면 보관함이 잠기고, 다시 들어오면 계산기로 돌아감
- **보안 설정**: 보관함 화면 캡처 금지(`FLAG_SECURE`), 앱 데이터 백업 제외

## 사용 방법

1. 앱을 설치하면 런처에 "계산기"로 보입니다.
2. 계산기에서 `1234`를 입력하고 `=`를 누르면 보관함이 열립니다.
3. 오른쪽 아래 **추가** 버튼으로 사진이나 동영상을 가져옵니다.
4. 보관함의 메뉴에서 **PIN 변경**으로 새 PIN(4~10자리 숫자)을 설정합니다.
5. 항목을 길게 누르면 삭제할 수 있습니다. 항목을 열면 메뉴에서 **갤러리로 내보내기**와 **삭제**를 할 수 있습니다.

PIN을 잊어버리면 앱 데이터를 삭제하기 전까지 보관함을 열 수 없습니다.

## 요구 사항

- Android 8.0(API 26) 이상
- 빌드: JDK 17, Android SDK(플랫폼 35, 빌드 도구 35.0.0)

## 빌드

```bash
./gradlew assembleDebug
```

APK 결과물: `app/build/outputs/apk/debug/app-debug.apk`

단위 테스트:

```bash
./gradlew testDebugUnitTest
```

## 구조

- `app/src/main/java/com/redmola/calchider/CalculatorActivity.kt`: 계산기 화면과 PIN 입력 처리
- `calc/CalculatorEngine.kt`: 순수 계산 로직(파서, 결과 형식)
- `data/PinManager.kt`: PIN 해시 저장과 검증
- `data/VaultRepository.kt`: 암호화 파일 가져오기, 목록, 썸네일, 삭제, 내보내기
- `security/CryptoManager.kt`: AES-GCM 암호화
- `security/VaultSession.kt`: 잠금 상태 관리
- `vault/VaultActivity.kt`: 보관함 목록 화면
- `vault/ViewerActivity.kt`: 사진/동영상 보기 화면
