# Refind Backend

Refind의 인증, 수색카드, 후보, 알림 및 외부 서비스 연동을 담당하는 API 서버입니다.

## 기술 스택

- Java 21
- Spring Boot 4.1
- Gradle
- Spring MVC
- Spring Data JPA
- Spring Security
- MySQL
- Flyway
- AWS S3

## 실행 준비

Java 21과 Docker Desktop이 필요합니다. 먼저 로컬 환경변수 파일을 만듭니다.

```bash
cp .env.example .env
```

`.env`의 `DB_PASSWORD`와 `DB_ROOT_PASSWORD`를 로컬에서 사용할 값으로 변경합니다. 실제 비밀번호가 담긴 `.env`는 Git에 커밋하지 않습니다.
로컬의 3306 포트를 다른 MySQL이 사용 중이면 `.env`의 `DB_PORT`를 3307 등 빈 포트로 변경합니다.

로컬 MySQL을 실행합니다.

```bash
docker compose up -d
docker compose ps
```

`dasi-find-mysql`과 `dasi-find-redis`의 상태가 모두 `healthy`가 되면 애플리케이션을 실행할 수 있습니다.

이메일 인증 메일을 보내려면 `.env`에 Gmail 계정과 Google 앱 비밀번호를 설정합니다.

```text
MAIL_USERNAME=your-account@gmail.com
MAIL_PASSWORD=your-google-app-password
MAIL_FROM=your-account@gmail.com
```

회원가입과 로그인 토큰 발급에 사용할 JWT 서명 키도 설정합니다. 서명 키는 32자 이상의 충분히 긴 난수를 사용하고 Git에 커밋하지 않습니다.

```text
JWT_SECRET=replace-with-at-least-32-random-characters
```

로컬 HTTP 환경은 `refreshToken`, `AUTH_COOKIE_SECURE=false`, `AUTH_COOKIE_SAME_SITE=LAX`를 사용합니다. 운영 HTTPS 환경은 반드시 `REFRESH_TOKEN_COOKIE_NAME=__Host-refresh_token`, `AUTH_COOKIE_SECURE=true`로 설정해야 합니다. Vercel `/api` rewrite를 사용하면 `AUTH_COOKIE_SAME_SITE=LAX`, CloudFront 주소를 브라우저에서 직접 호출하면 `AUTH_COOKIE_SAME_SITE=NONE`을 사용합니다.

이미지 업로드를 로컬에서 실제로 호출하려면 `.env`의 `AWS_REGION`,
`AWS_S3_BUCKET`을 개발용 비공개 버킷에 맞게 설정하고 AWS SDK 기본 자격증명
체인에서 읽을 수 있는 로컬 프로필을 사용합니다. AWS Access Key는 저장소나
`.env`에 커밋하지 않습니다. 테스트에서는 S3 저장소를 모킹하므로 실제 AWS
자격증명이 필요하지 않습니다.

AI 전처리 서버는 BE와 별도 서비스로 운영합니다. AI 분석을 선택하면 BE는 사용자 입력을 검증하고
본인 소유 이미지의 Presigned URL을 만든 뒤 AI 서버에 JSON으로 전달합니다.
등록 전 분석은 입력한 글에서 재질을 제안합니다. 등록 후 순위 비교에서는 [사진 비교 설정](docs/integration/local-ai.md#선택적으로-사진-비교-켜기)을 켜면 본인 사진과 검증한 습득물 사진도 사용할 수 있습니다.
자동 선별을 함께 켜면 수색 중인 카드마다 사진이 있는 상위 후보 5개를 고릅니다. DATA는 기본 하루 30회 안에서 사진을 수집하고 BE는 사진이 추가된 후보를 다시 비교합니다.

[보관 상태 확인](docs/integration/local-ai.md#습득물-보관-종료-반영하기)을 켜면 사진이 없는 후보도 별도로 확인합니다. 보관 종료가 확인된 습득물은 후보와 알림에서 빠집니다. 수색카드는 계속 다른 물건을 비교합니다.
로컬 AI 서버를 8001번 포트로 실행한 뒤 BE에 다음 주소를 설정합니다.

```text
AI_ANALYSIS_BASE_URL=http://127.0.0.1:8001
```

주소가 비어 있으면 AI 분석 요청은 `AI5031`을 반환합니다. 사용자가 [직접 입력](docs/integration/ai-analysis-api.md#직접-입력)을 선택하면 `POST /api/v1/search-card-analyses/manual`로 받은 `analysisId`로 수색카드를 등록·수정할 수 있습니다. 두 방식 모두 사진이 없으면 `imageIds`에 빈 배열을 보냅니다.

카드를 저장하면 AI 연결 여부와 관계없이 비교 작업이 DB에 남습니다. 주소를 비워 뒀다면 위 설정을 적용하고 BE를 재시작하세요. 실제 진행 상황은 [`matchingStatus`](docs/integration/matching-recovery.md#비교-상태)로 확인합니다. 경찰관서 일일 수집과 새 습득물 재매칭 방법은 [경찰 습득물 연동과 테스트](docs/integration/local-ai.md)에 정리했습니다.

## 회원 탈퇴

[회원 탈퇴 API와 삭제 범위](docs/integration/withdrawal.md)에 본인 확인, 전체 기기 세션 차단과 사진 삭제 재시도 경계를 정리했습니다. 현재 Flyway V16에서 동작합니다.

## 수색카드 사진 수정

사진 보관과 [AI 사진 분석 동의](docs/integration/ai-analysis-api.md#사진-분석-동의)는 별개입니다. 입력 분석과 카드 등록·수정 시 `photoAnalysisConsent`를 각각 보냅니다. 명시적으로 동의한 경우에만 AI 서버에 수색카드 사진을 전달할 수 있습니다. 기본값은 기존 카드를 포함해 `false`입니다.

[동시 수정 충돌을 방지](docs/integration/ai-analysis-api.md#수정-중-변경-충돌-방지)하려면 수정을 시작한 시점의 `analysis.analysisId`를 `expectedAnalysisId`로 전송합니다. 먼저 저장한 수정이 있으면 HTTP 409를 반환합니다. 사진 분석에 새로 동의할 때는 선택한 사진 ID를 반드시 포함합니다.

`PATCH /api/v1/search-cards/{searchCardId}`의 선택 필드 `imageIds`는 저장할 최종 사진 ID 목록입니다. 기존 요청과 같이 생략하거나 null을 보내면 기존 사진을 유지합니다. 빈 배열은 모든 사진을 제거합니다. 총 5장까지 기존 사진과 본인의 새 미연결 사진을 함께 보낼 수 있습니다. 중복 ID나 다른 카드의 사진은 허용하지 않습니다. 저장이 완료되면 빠진 사진의 실제 파일은 삭제 대기 작업으로 정리합니다.

## 실행

```bash
./gradlew bootRun --args='--spring.profiles.active=local'
```

서버는 기본적으로 `http://localhost:8080`에서 실행됩니다.

시작 시 Flyway가 `src/main/resources/db/migration`의 migration을 순서대로 적용합니다. 로컬 DB에서는 `flyway_schema_history` 테이블로 적용 이력을 확인할 수 있습니다.

상태 확인:

```text
GET http://localhost:8080/actuator/health
```

Spring Security가 추가된 상태이므로 인증 설정 구현 전에는 임시 비밀번호가 로그에 출력될 수 있습니다.

## 테스트 및 빌드

수색카드는 생성일 기준 30일째 `23:59:59`까지 유효합니다. 자동 만료 작업은
시작 10초 후부터 1분 주기로 만료 시각을 지난 `ACTIVE` 카드를 `EXPIRED`로 전환합니다.
`app.search-card.expiration-interval`, `app.search-card.expiration-initial-delay`로
주기를 조정할 수 있습니다. 만료된 카드의 수정·수색 종료 요청은 작업 실행 전에도
거절하며, 조회·삭제는 가능합니다. 만료 시 데이터는 보존됩니다. 만료 3일 전부터 예고를 한 번, 기한이 지나면 종료 안내를 한 번 서비스 알림으로 생성합니다.

요청 DTO의 클래스명과 파일명은 `ReqDTO`, 응답 DTO는 `ResDTO` 접미사를 사용합니다.
예: `LoginReqDTO.java`, `LoginResDTO.java`. 공통 응답은 `ApiResDTO`, AI 연동 DTO에도
같은 규칙을 적용합니다. 도메인별 `dto/request`, `dto/response` 패키지 구조를 유지합니다.

```bash
./gradlew test
./gradlew build
```

테스트는 `test` 프로필과 In-Memory H2 Database를 사용하여 로컬 MySQL 없이 실행됩니다.

제출 기획서 기준 후보·습득물 저장 구조와 선택 실행하는 MySQL 검증 방법은
[`docs/integration/candidate-storage.md`](docs/integration/candidate-storage.md)를 참고합니다.

후보 목록·상세·읽음·피드백 API와 제외/복원·오래된 점수 처리 정책은
[`docs/integration/candidate-api.md`](docs/integration/candidate-api.md)에 정리되어 있습니다.

홈 요약과 수색카드 후보 집계는 [`docs/integration/home-api.md`](docs/integration/home-api.md)를
참고합니다. 홈의 미확인 알림 수는 실제 저장된 알림을 집계합니다.
알림 목록·읽음·미확인 개수 API는 [`docs/integration/notification-api.md`](docs/integration/notification-api.md)를
참고합니다. 카드별 비교가 끝나면 상위 5개에서 근거와 중복 여부를 확인해 서비스 알림을 생성합니다.
이메일은 수신에 동의한 회원에게 이번에 생성한 후보 알림을 한 통으로 묶어 보냅니다. 실제 발송에는 SMTP 설정이 필요합니다. V11은 메일 대기열, V12는 [비교와 알림 복구](docs/integration/matching-recovery.md), V13은 검증한 습득물 사진 식별자를 추가합니다. 발송 결과가 불명확한 경우 중복 방지를 위해 자동으로 다시 보내지 않습니다.

## 프로필

| Profile | 용도 | Database |
|---|---|---|
| `local` | 로컬 개발 | MySQL |
| `test` | 자동 테스트 | H2 In-Memory |
| `prod` | 운영 배포 | Docker 내부 MySQL |

AWS EC2 운영 배포 절차는 [`docs/deployment/aws-ec2.md`](docs/deployment/aws-ec2.md)를 참고합니다.

## Git Flow

기능 브랜치는 Issue와 PR 단위로 `develop`에 병합합니다. `develop` push의 BE CI가 통과하면 해당 커밋을 `main`으로 자동 승격한 뒤 EC2 운영 배포를 실행합니다. 따라서 `develop` 머지는 운영 배포 승인을 겸합니다.

모든 작업은 Issue 생성 후 `develop`에서 작업 브랜치를 생성해 진행합니다.

```text
feat/{Issue 번호}-{작업 내용} → develop → main
```

자세한 규칙은 Organization의 `.github/CONVENTION.md`를 확인해 주세요.
