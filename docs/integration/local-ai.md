# 경찰 습득물과 수색카드 자동 비교

등록 또는 수정한 수색카드가 DB에 저장되면 BE가 보유한 습득물 중 관련 항목을 골라 AI에 순위를 요청한다. 카드를 등록할 때마다 경찰청 API를 호출하지 않는다. 경찰청 목록을 먼저 가져와야 실제 후보가 생긴다.

## 로컬에서 실제 목록으로 실행하기

각 단계는 해당 저장소 폴더에서 실행한다. 운영 DB와 분리된 로컬 환경을 사용한다.

1. **DATA**에서 경찰관서 습득물 조회 서비스 이용 승인을 받은 인증키를 로컬 `.env`의 `DATA_GO_KR_PORTAL_KEY`에 넣는다. 다음 명령은 한국 날짜로 오늘까지 30일을 전국 범위로 조회한다. 호출 한도가 작으면 `--start YYYYMMDD --end YYYYMMDD`로 기간을 줄인다. 인증키와 수집 파일은 공유하거나 커밋하지 않는다.

   ```bash
   python3 -m collectors.police_items
   ```

2. **AI**에서 가상 환경, 의존성과 순위 계산용 모델을 준비한다. 현재 기본 텍스트 모델은 BGE-M3다. 최초에는 다운로드와 로딩 시간이 필요할 수 있다.

   ```bash
   source .venv/bin/activate
   DEVICE=cpu python -m uvicorn main:app --host 127.0.0.1 --port 8001 --no-access-log
   ```

3. **BE**에서 [실행 준비](../../README.md#실행-준비)에 따라 로컬 설정과 MySQL, Redis를 준비한다. 다음 명령은 시작 시 지정한 JSON 배열을 한 번만 읽는다.

   ```bash
   AI_ANALYSIS_BASE_URL=http://127.0.0.1:8001 ./gradlew bootRun \
     --args='--spring.profiles.active=local --refind.police-items-file=../DATA/data/processed/police_items.json'
   ```

   로그의 `inserted`, `updated`, `unchanged`를 확인한다. 출처·관리번호·순번이 같으면 변경된 정보만 갱신한다. 잘못된 행이나 내용이 다른 중복 행이 있으면 전체 입력을 취소한다. 다음 실행부터 같은 DB를 쓰면 파일 옵션은 생략해도 된다. 목록을 갱신할 때는 다시 수집하고 파일 옵션을 지정한다. 이번 파일에 빠진 기존 행은 보존한다.

4. **FE**를 로컬 BE에 연결해 로그인한다. 수집 기간에 해당하는 물품명, 색상, 분실일을 입력해 카드를 등록한다. AI 분석을 건너뛰려면 [직접 입력](ai-analysis-api.md#직접-입력)을 선택한다. 등록 후 [비교 상태](matching-recovery.md#비교-상태)를 확인하고 후보가 생기면 목록과 상세에서 점수, 비교 근거, 관리번호와 보관기관을 확인한다.

## 매일 들어오는 경찰관서 목록 반영하기

같은 파일을 읽을 수 있는 환경에서 DATA와 BE를 각각 실행한다. 위 단발 명령과 구분해 사용한다. 로컬 AI와 DB는 앞 절과 동일하게 준비한다.

**DATA**에서 실행하면 한국 시각으로 어제까지 최근 30일을 조회하고 이후 자정마다 갱신한다. 당일 습득 기록은 다음 날 조회 대상이다. `--once`를 붙이면 한 번 확인한 뒤 종료한다.

```bash
python3 -m collectors.daily_police_items
```

포털기관을 포함하려면 위 명령 대신 `python3 -m collectors.daily_police_items --include-portal`을 실행한다. 두 출처의 전체 페이지를 검증한 후 같은 `police_items.json`을 교체한다. 한 출처가 실패하면 이전 파일을 유지한다. 출처가 다르면 같은 관리번호와 순번도 별도 항목이다.

**BE**에서 파일 경로와 감시 옵션을 함께 지정한다. 지정한 파일이 없어도 기동하며 첫 파일이 도착하면 읽는다. 이후 1분마다 파일 교체 여부를 확인한다. OS에 예약 작업을 추가하지 않는다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:8001 ./gradlew bootRun \
  --args='--spring.profiles.active=local --refind.police-items-file=../DATA/data/processed/police_items.json --refind.watch-police-items'
```

- DATA가 전체 파일을 완성한 뒤 한 번에 교체한다. BE는 오류가 있는 파일을 반영하지 않고 다음 확인 때 재시도한다. 파일을 직접 편집하면서 감시하지 않는다.
- 저장 후 만료되지 않은 활성 카드만 순서대로 확인한다. 카드 입력을 마지막으로 저장한 뒤 들어오거나 수정된 관련 습득물을 찾는다. 카드 저장과 수집이 겹치면 파일 입력을 시작한 시각까지 포함한다. 같은 카드 분석과 습득물 버전에 이미 점수가 있으면 AI로 다시 보내지 않는다.
- 새 자료가 많으면 한 카드당 30건씩 나눠 비교한다. 각 묶음 사이에 새로 등록한 카드도 처리한다. 재비교 대기열이 가득 차면 1분마다 다시 확인한다. 일시적인 비교 실패는 한 번 재시도하며, 계속 실패해도 DB에 남은 작업을 다음 복구 주기에 다시 확인한다.
- 수집 성공 기록은 DB 반영까지 보장하지 않는다. BE를 오래 중지해 최신 파일에 없는 기간은 단발 수집기로 별도 폴더에 다시 수집해 읽어야 한다. 이 방식은 로컬 BE 한 대를 기준으로 하며 전국 데이터 처리량과 운영 비용은 실측 전이다.

## 선택적으로 사진 비교 켜기

사진 비교와 자동 수집은 기본적으로 꺼져 있다. 본인이 관리하는 비공개 AI 서버에서만 켠다. 위에서 준비한 목록을 그대로 사용한다. 사진과 JSON은 공개 저장소나 웹 정적 폴더에 넣지 않는다.

**DATA**의 별도 터미널에서 실행한다. 처음에는 사진을 요청하지 않고 전체 목록과 기존 사진을 동기화한다. 네트워크 요청 없이 연결만 확인하려면 `--max-downloads 0`으로 실행한다.

```bash
python3 -m pip install -r requirements-photos.txt
python3 -m collectors.police_photos --watch --selection data/selected.json --max-downloads 30
```

사진을 지원하는 **AI** 버전을 먼저 준비한다. **BE**는 V16까지 적용한 로컬 DB로 다음과 같이 실행한다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:8001 ./gradlew bootRun \
  --args='--spring.profiles.active=local --refind.police-items-file=../DATA/data/with_photos/police_items.json --app.matching.photo-directory=../DATA/data/with_photos/images --refind.photo-selection-file=../DATA/data/selected.json --refind.watch-police-items'
```

1. BE는 1분마다 카드와 후보를 다시 확인한다. 새 습득물 목록을 반영하는 동안에는 전체 재매칭이 끝날 때까지 선별을 보류한다. 개별 카드 등록·수정 중에는 해당 카드만 기다린다.
2. 활성 카드마다 현재 분석과 일치하는 양수 점수 후보 중 사진을 받을 수 있는 상위 5개를 고른다. 이미 받은 사진도 5개에 포함한다. 사용자가 제외한 후보와 분실일보다 먼저 습득한 물건은 건너뛴다. 습득일이 비어 있으면 비교 대상에 남긴다.
3. 모든 카드의 1순위부터 차례로 모아 중복을 제거한다. `selected.json`에는 `source`, `atc_id`, `found_sequence`만 기록한다. 수색카드 정보, 사용자 식별자, 점수와 사진 주소는 담지 않는다.
4. DATA는 1분마다 두 목록보다 새롭고 3분 이내에 갱신된 선별 파일을 확인한다. 자동 모드의 기본 한도는 출력 폴더별 한국 날짜 하루 30회다. 실패도 포함하며 재시작해도 유지하려면 `data/with_photos/photo-attempts.json`을 보존한다. 비어 있거나 오래된 선별 파일로는 새 요청을 보내지 않는다.
5. 사진이 추가되면 BE가 같은 후보의 적합도와 추천 근거를 다시 계산한다. 사진이 도착하기 전에 글 기반 후보 알림이 먼저 갈 수 있다. 같은 후보의 점수가 바뀌어도 재알림하지 않는다. 사진을 받지 못하면 기존 정보로 비교한다.

두 프로세스는 Ctrl+C로 종료한다. 일일 목록 수집은 별도다. 기존 사진만 사용하려면 BE에서 `--refind.photo-selection-file`을 생략하고 DATA의 사진 감시 프로세스를 실행하지 않는다.

### 사진 처리 기준

- `image_sha256`은 JPEG 바이트의 SHA-256 소문자 64자리다. 필드 생략 시 기존 사진을 유지하고 명시적인 null은 연결을 해제한다. 값이 바뀌면 습득물 버전이 바뀌고 활성 카드에 대해 다시 평가한다. 폴더 설정만 바꾸거나 파일만 복구하면 기존 평가를 자동으로 다시 계산하지 않는다.
- [사진 분석에 동의](ai-analysis-api.md#사진-분석-동의)한 활성 카드만 사용자 사진을 읽는다. 기존 카드와 동의하지 않은 카드에서도 공개 습득물 사진은 수색카드의 글과 비교할 수 있다.
- BE는 카드에 연결된 본인 사진 중 실제 사진을 우선하고 없으면 참고 사진을 쓴다. 같은 유형에서는 등록 ID가 가장 작은 1장을 고른다. 카드 사진은 최대 10 MiB, 습득물은 파일명과 내용이 일치하는 최대 256 KiB JPEG만 사용한다. 개인 저장소 키나 로컬 경로를 순위 요청에 넣지 않는다.
- 등록 전 입력 분석과 등록 후 순위 비교는 별도다. 순위 요청은 비교할 사진을 `imageBase64`로, 반대편 사진과 비교할 글을 `visualText`로 보낸다. 사진을 읽지 못하면 남은 정보로 비교한다. 두 사진이 있으면 사진끼리도 비교한다. 사진 항목 점수를 받은 후보의 `scorePolicyVersion`은 `ranking-photo-v1`이다. 사진 파일은 후보 상세의 공개 URL로 변환하지 않는다.
- GPT Vision으로 사진을 보내는 단계는 서비스에 연결하지 않았다. 로컬 AI로 처리한다.

## 습득물 보관 종료 반영하기

선택 기능이다. 수색 중인 카드에서 유효한 후보를 모아 **BE**가 1분마다 확인 대상을 전달한다. 사진이 없거나 오늘 수집한 목록에 없는 후보도 포함한다. 사용자가 제외한 후보는 해당 카드에서 건너뛴다. 같은 습득물이 여러 카드에 있으면 한 번만 확인한다.

**BE**에서 목록 감시를 시작한다. 아래 명령은 사진 수집 없이 실행하는 예다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:8001 ./gradlew bootRun \
  --args='--spring.profiles.active=local --refind.police-items-file=../DATA/data/processed/police_items.json --refind.watch-police-items --refind.custody-selection-file=../DATA/data/custody/selected.json --refind.custody-ended-file=../DATA/data/custody/ended.json'
```

**DATA**에서 기존 `DATA_GO_KR_PORTAL_KEY`와 출처별 상세 조회 권한을 사용한다. `--max-requests 0`이면 키 없이 파일 연결만 확인한다.

```bash
python3 -m collectors.police_custody --selection data/custody/selected.json \
  --output data/custody/ended.json --max-requests 30 --watch
```

- 사진 비교와 함께 쓸 때는 위 사진용 BE 명령에 두 `--refind.custody-*` 인자를 추가해 서버 하나만 실행한다. DATA 사진 명령에는 `--custody-ended data/custody/ended.json`을 추가한다. 보관 조회 파일과 사진 선별 파일은 경로를 분리한다.
- 선별 파일은 출처·관리번호·순번만 담은 배열이다. DATA는 유효한 선별 파일에서 기본 하루 30회까지 상세 조회하며, 기존 후보도 다시 확인한다. 사진 요청 한도와 별개다. 조회보다 후보 등록과 알림이 먼저 이뤄질 수 있다.
- [경찰관서](https://www.data.go.kr/data/15058696/openapi.do)와 [포털기관](https://www.data.go.kr/data/15057670/openapi.do)의 단건 상세 응답에서 식별자가 일치하고 `csteSteNm`이 프로젝트에서 정한 명시적 종료 문구와 일치할 때만 DATA가 종료 파일에 누적한다. 이관, 보관기관 변경, 목록 누락, 조회 실패와 모르는 상태는 종료 근거로 쓰지 않는다.
- 종료 파일은 `{"custody_ended":[{"source":"POLICE","atc_id":"EXAMPLE","found_sequence":"1"}]}` 형식이다. 별도 배열 파일을 잘못 지정하거나 잘못된 키가 하나라도 있으면 해당 파일을 반영하지 않는다. BE는 이 파일을 목록보다 먼저 확인하며, 새 목록이 없어도 적용한다. 수집 파일과 요청 기록은 비공개로 보존한다.
- V14의 `police_item.custody_ended`가 참이면 후보 조회·신규 비교·사진 선별과 발송 대기 메일 대상에서 제외한다. 카드 상태와 기존 피드백, 중복 알림 방지 이력은 유지한다. 종료 기록은 기존 목록을 다시 읽거나 종료 파일이 비어도 자동으로 해제되지 않는다.

## 비교 기준과 동작 범위

- 등록 시 `initialCandidateCount`는 저장 시점의 0이다. 수정 시 `rematchScheduled`는 AI 주소가 설정돼 즉시 실행을 요청했는지 나타낸다. `false`여도 작업은 저장되며 진행 상황은 [`matchingStatus`](matching-recovery.md#비교-상태)로 확인한다.
- 카드 등록·수정 직후에는 저장이 완료된 활성 카드만 처리한다. 물품명·브랜드 관련 단어나 물품 분류가 맞는 항목을 찾고, 날짜와 색상 등을 고려해 최대 30건을 추린다. 관련 항목이 없으면 AI 요청을 생략한다. 지역으로 제한하지 않는다.
- BE는 텍스트, 분류·색상 등 속성과 날짜를 `POST /v1/rankings`에 보낸다. 사진 점수는 위 옵션을 켰을 때만 사용하며 위치 점수는 비워 둔다. 총점은 0~100점으로 환산하며 근거 충족도는 6개 항목 중 비교 가능한 항목의 비율이다. 점수는 유사도를 나타내며 최종 확인은 보관기관에서 진행한다.
- AI 응답을 저장하기 전에 카드의 분석 ID, 활성 상태, 유효 기간과 습득물 버전을 다시 확인한다. 평가할 수 있는 후보를 저장하고 기본 5개씩 보여준다. 사용자가 제외한 후보는 재평가 후에도 제외되며 다음 순위가 올라온다.
- 서버 한 대에서 한 번에 한 카드씩 처리한다. 일시적인 통신·서버·DB 오류는 한 번 재시도한다. 미완료 작업과 알림 대상은 V12부터 DB에 기록한다. [재시작과 작업 복구](matching-recovery.md)에서 다시 실행하는 조건을 확인한다.
- 카드별 비교를 마치면 [후보 알림 조건](notification-api.md)을 확인한다. 두 출처의 최신 실데이터와 상태 표기는 인증키 확보 후 확인한다. 실제 방문 전 보관기관에 문의한다.

## 인증키 없이 로컬 연동 테스트하기

가상 사용자와 테스트용 메모리 H2에서 실행한다. AI 서버는 실제로 호출한다. AWS, 경찰청 API와 유료 AI 키는 필요하지 않다.

**AI**에서 다음 명령으로 모델 다운로드를 차단한 서버를 실행한다.

```bash
source .venv/bin/activate
HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 DEVICE=cpu \
  python -m uvicorn main:app --host 127.0.0.1 --port 18091 --no-access-log
```

**BE**에서 Java 21로 실행한다. 테스트는 아래 주소가 정확히 일치할 때만 켜진다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:18091 ./gradlew test \
  --tests '*LocalAiIntegrationTest' --rerun-tasks
```

사진 없는 분석과 수정·등록, 가상 지갑·우산 중 관련 항목 선별, 실제 순위 요청, 자동 저장과 목록·상세 조회를 확인한다. 등록 후 뒤늦게 들어온 테스트 지갑과 수정된 물품명이 같은 후보에 반영되고 후보 알림이 한 건으로 유지되는지도 검증한다. 합성 지갑 사진을 실제 업로드 경로로 보내고 저장소만 모의 처리한다. 두 사진의 점수와 추천 근거가 저장되고 습득물 사진 연결 해제 후 중복 알림 없이 재평가되는지도 검사한다. 순위 테스트에는 로컬에 캐시된 텍스트·이미지 모델이 필요하다. 모델이 없으면 `--tests '*LocalAiIntegrationTest.registerWithoutPhoto'`로 사진 없는 등록만 실행할 수 있다. 검증 후 AI 서버는 Ctrl+C로 종료한다.
