# Refind 서비스 알림과 후보 이메일 (#67, #79, #81, #93)

명세 25~28의 조회·읽음 API와 홈의 실제 미확인 알림 수를 연결한다.

## 경로 및 동작

| Method | 경로 (/api/v1 생략) | 응답 result |
| --- | --- | --- |
| GET | /notifications | content, page, size, totalElements, hasNext |
| POST | /notifications/{notificationId}/read | notificationId, isRead=true |
| POST | /notifications/read-all | updatedCount |
| GET | /notifications/unread-count | unreadCount |

- 모든 API는 Access Token 필수. 비로그인 COMMON4011, 존재하지 않는 사용자 토큰 AUTH4012.
- 목록은 본인 알림만 조회. unreadOnly=false, page=0, size=20 기본값이며 size=1~100, page>=0. 정수 범위를 넘는 offset이나 잘못된 쿼리는 COMMON4001.
- 정렬은 createdAt DESC, id DESC. 읽지 않은 알림 필터도 같은 정렬/페이지를 따른다.
- 개별 읽음은 타인 알림이면 COMMON4031, 없으면 COMMON4041. 잘못된 ID는 COMMON4001.
- readAt이 null일 때만 갱신하는 조건부 SQL을 사용한다. 이미 읽은 알림의 최초 시간은 보존하며 반복 요청도 200이다.
- 전체 읽음은 본인의 미확인 행만 한 번의 UPDATE로 변경한다. updatedCount는 실제 변경 건수이며 반복하면 0이다. 해당 UPDATE 후 생성된 알림은 자동으로 읽음 처리하지 않는다.
- GET은 상태를 변경하지 않는다. 알림의 읽음과 후보 viewedAt·피드백·재알림 금지는 독립적이다.
- 홈 unreadNotificationCount는 동일한 사용자별 미확인 알림 집계를 사용한다. 활성 카드가 없어도 정상 집계한다.

## 저장 구조 및 연결

Flyway V10에서 notification을 추가한다. user_id FK, 선택 candidate_id/search_card_id FK, type/title/message/created_at/read_at을 저장한다. isRead는 readAt 존재 여부로 계산하고 중복 플래그를 저장하지 않는다.

| type | referenceType | referenceId |
| --- | --- | --- |
| NEW_CANDIDATE | CANDIDATE | 후보 ID |
| SEARCH_EXPIRING | SEARCH_CARD | 수색카드 ID |
| SEARCH_EXPIRED | SEARCH_CARD | 수색카드 ID |
| SYSTEM | null | null |

- 수신자/후보/수색카드는 저장된 엔티티여야 한다. 생성 팩토리는 후보·카드 소유자가 수신자와 같은지 확인한다.
- DB는 타입과 참조 조합을 CHECK로 검증한다. 소유권 일치 검증은 생성 팩토리의 책임이며 후속 생성 코드는 이 팩토리를 사용해야 한다.
- referenceType/referenceId는 실제 FK 연결에서 도출한다. 임의 URL을 받아 저장하지 않는다.
- 사용자/참조 후보/참조 카드 삭제 시 관련 알림은 FK CASCADE로 삭제한다. 카드 삭제는 후보를 거쳐 후보 알림까지 삭제한다. 시스템 알림과 다른 카드/사용자 알림은 유지된다.
- 오래된 평가·제외된 후보의 과거 알림은 카드가 삭제되지 않았다면 기록으로 남는다.
- 알림 목록을 연 뒤 보관이 종료되거나 알림이 삭제되면 개별 읽음에서 404가 발생할 수 있다. 후보 알림은 이때도 원래 후보 ID로 이동한다. 이미 발송된 이메일도 같은 [후보 알림 링크 처리](candidate-api.md#후보-알림-링크)를 따른다.
- 보관 종료가 확인된 후보 알림은 중복 방지 이력만 유지한다. 알림 목록·미확인 수·전체 읽음에서 제외하고 단건 읽음은 404를 반환한다. 아직 발송 전인 메일은 후보를 다시 확인하며 대상이 전부 제외되면 건너뛴다. 이미 발송된 메일은 회수하지 않는다.
- title은 1~200자, message는 1~2000자(공백만 있는 값 불가).
- 사용자/생성시각 정렬 인덱스와 사용자/readAt 인덱스를 추가한다.

## 후보별 서비스 알림

1. 등록·수정 후 최초 비교는 후보와 알림을 같은 트랜잭션에서 저장한다. 경찰관서 목록 갱신은 한 카드의 모든 묶음을 저장한 뒤 한 번 평가한다. 마지막 묶음이 정확히 30건이어도 다음 조회에서 끝을 확인한다.
2. 카드 행을 잠그고 분석 ID와 수색 중·만료 전 조건을 확인한다. 후보 피드백 변경도 같은 카드부터 잠근다. 최신 평가와 제외 상태를 반영한 상위 5개에서 이번에 생성하거나 재평가한 후보만 검토한다.
3. `ranking-text-v1`과 `ranking-photo-v1` 모두 사진 점수만으로는 알리지 않는다. 임시 기준은 물품명·분류·색상 중 서로 다른 2가지 이상의 일치 근거다. 각 근거의 항목 점수, 종합 점수와 근거 충족도가 양수여야 한다. 분실일보다 이른 습득, 날짜만 같은 경우는 제외한다. 점수에 80점 같은 고정 하한을 두지 않는다. 실사용 자료로 오알림과 누락을 더 검증해야 한다.
4. `notificationSuppressed` 또는 기존 알림이 있으면 건너뛴다. 같은 후보의 읽음·정정·제외 취소로는 다시 알리지 않는다. `NEW_CANDIDATE`는 후보별 한 건이며 제목·본문은 생성 시점의 기록이다. 별도 생성 API는 없다.

## 수색 기간 안내

- 카드의 만료일을 기준으로 3일 전 자정부터 기한까지 `SEARCH_EXPIRING`을 한 번 생성한다. 서버가 늦게 기동해도 기한 전이면 실제 만료 날짜를 표시한다.
- 기한을 지났다면 예고를 건너뛰고 `SEARCH_EXPIRED` 생성과 카드 만료 처리를 함께 커밋한다. 해당 카드가 여전히 활성 상태인지 잠근 뒤 확인한다. 찾음·수색 중단 카드는 건너뛴다.
- 홈과 같은 서버 날짜를 기준으로 처리한다. 100개씩 조회하고 카드별로 기존 알림을 확인한다. 읽은 알림도 중복 확인에 포함한다. 두 안내 모두 수색카드로 연결하며 이메일은 발송하지 않는다.

## 수신 동의 이메일

- 수신에 동의한 사용자에게만 같은 카드에서 이번에 생성한 알림을 한 통에 묶는다. 저장 완료 후 별도 작업자가 활성 상태, 수신 동의, 소유자, 상위 5개, 후보 버전과 알림 금지를 다시 확인한다. 실제 SMTP 호출은 DB 트랜잭션 밖에서 수행한다.
- 기존 `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM`을 쓴다. 발송 설정이 없으면 서비스 알림만 남긴다. 후보 주소는 `CORS_ALLOWED_ORIGINS`의 첫 유효한 HTTPS 출처와 `/candidates/{id}`로 구성한다. HTTPS 주소가 없으면 로컬 HTTP 주소만 허용한다. 운영 시 FE 주소를 먼저 둔다.
- 메일 설정과 수신 동의가 있으면 서비스 알림과 같은 트랜잭션에서 V11의 `candidate_mail_task`와 `candidate_mail_entry`를 기록한다. 수신 주소와 본문을 복사하지 않는다. 한 알림 ID는 한 발송 작업에만 포함한다. 카드 삭제 시 작업과 상세도 삭제한다.
- 커밋 직후 작업자를 깨우고 기동 10초 후부터 1분마다 누락된 작업을 확인한다. 한 번에 32건씩 꺼낸다. 발송 전 조회가 실패하면 트랜잭션이 취소되어 대기 상태가 유지된다. 수신을 취소했거나 종료된 카드 등 대상이 없으면 `SKIPPED`로 마친다.
- 발송 직전 작업 행을 잠그고 `PENDING`에서 `SENDING`으로 전환한다. 발송 성공은 `SENT`로 기록한다. SMTP 연결 거부는 대상과 수신 동의를 재확인하고 한 번 더 시도한다. 두 번 모두 거부되면 `FAILED`로 기록한다.
- 수락 여부가 불분명한 전송 오류 또는 15분 넘게 남은 `SENDING`은 `UNCERTAIN`으로 표시한다. 자동 재발송하지 않는다. 발송 시작 기록과 SMTP 수락 사이에 중단되면 메일이 누락될 수 있으므로 해당 상태는 운영자가 발송처 기록과 대조한다. 서비스 알림은 남는다.
- 비교 도중에 중단되면 V12의 작업 기록과 후보별 알림 대기 표시로 [미완료 비교와 알림 판단을 복구](matching-recovery.md)한다. 이미 생성된 메일 작업은 위 발송 상태를 따른다.

## 검증

```bash
./gradlew build --no-daemon
```

폐기 가능한 독립 MySQL을 준비한 뒤 아래 검증을 실행한다. 준비 방법은 [후보 저장 구조](candidate-storage.md) 참조. 운영/공유 DB는 사용하지 않는다.

```bash
DASI_MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/candidate_test?serverTimezone=Asia/Seoul' \
  ./gradlew test --tests '*NotificationApiMySqlIntegrationTest' --no-daemon
```

권한, 정렬·페이지·필터, 반복 읽음과 실제 변경 수, null 참조, 후보 읽음과의 독립성, 홈 집계, 삭제 연계, MySQL V1~V16 및 CHECK/FK 검증을 포함한다.

`CandidateMailTest`는 별도 계정 없이 모의 발송기와 루프백 SMTP 수신기를 사용한다. 실제 외부 메일함 도착은 별도 확인이 필요하다.
