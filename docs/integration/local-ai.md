# Refind 로컬 AI 연동 테스트

사진 없이 분석한 수색카드를 사용자가 수정해 저장하고 다시 읽는 과정을 검증한다.
Spring 테스트는 가상 사용자, 테스트용 인증 정보, 메모리 H2를 사용한다. 분석은 실제 로컬
FastAPI에 HTTP로 요청한다. 각 테스트가 끝나면 DB 변경은 롤백한다.
운영 DB, AWS, 경찰 API, OpenAI 키는 필요하지 않다.

## 1. 분석 서버 실행

AI 저장소에서 README에 따라 가상 환경과 의존성을 준비한다. 아래 명령은 외부 모델
다운로드를 막고 로컬 접속만 허용한다. 등록 테스트는 모델 파일이 없어도 실행된다.

```bash
source .venv/bin/activate
HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 DEVICE=cpu \
  python -m uvicorn main:app --host 127.0.0.1 --port 18091 --no-access-log
```

## 2. 사진 없이 등록

다른 터미널에서 BE 저장소로 이동해 Java 21로 실행한다.
아래 주소가 정확히 일치할 때만 연동 테스트가 켜진다. 기본 빌드에서는 건너뛴다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:18091 ./gradlew test \
  --tests '*LocalAiIntegrationTest.registerWithoutPhoto' --rerun-tasks
```

1. 카드지갑 설명을 보내 `text-rules-v1`의 재질 제안과 `analysisId`를 받는다.
2. 분석 원본을 재조회하고 물품명, 색상, 재질, 특징을 변경해 등록한다.
3. 목록과 상세에서 남색 카드지갑과 인조가죽이 조회되고 원본은 그대로인지 확인한다.

## 3. 선택 사항인 후보 순위 확인

AI 서버에 BGE-M3 모델이 이미 캐시된 경우에만 실행한다. 캐시가 없으면 오프라인
설정 때문에 추론할 수 없다. 최초 로딩이 느리면 BE의 응답 대기 시간도 확인한다.

```bash
AI_ANALYSIS_BASE_URL=http://127.0.0.1:18091 ./gradlew test \
  --tests '*LocalAiIntegrationTest.rankAndReadCandidates' --rerun-tasks
```

확인한 카드와 가상의 지갑·우산을 `/v1/rankings`에 보낸다. 테스트 코드에서만
총점을 100점 척도로 바꿔 두 후보를 저장한 뒤 목록과 상세에서 순위와 항목별 점수를 검증한다.
근거 충족도와 정책 버전도 테스트용이다. 이 테스트는 운영 자동 매칭이나 알림을 실행하지 않는다.

검증이 끝나면 AI 서버를 실행한 터미널에서 Ctrl+C로 종료한다.
개발 서버를 평소 포트로 실행할 때는 [BE README](../../README.md)의 설정을 따른다.
