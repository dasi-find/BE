# 수색카드 직접 입력과 AI 분석 계약

## 직접 입력

AI 분석을 건너뛰거나 분석 실패 후 직접 입력을 선택하면 FE는 인증된 `POST /api/v1/search-card-analyses/manual`을 호출합니다. 일반 분석 요청(`POST /api/v1/search-card-analyses`)과 같은 본문을 보냅니다. 색상은 `color`, 사진은 `imageIds`로 보내고 사진이 없으면 빈 배열을 사용합니다.

BE는 동일한 입력 검증과 사진 소유권 확인을 거친 뒤 사진 URL을 만들거나 AI에 요청하지 않고 입력 내용을 저장합니다. 응답의 `result`는 일반 분석과 같은 구조이며 `modelVersion`은 `manual-v1`, `materials`는 빈 배열, `ocrText`는 `null`입니다. `features`는 아래 설명처럼 구분자 없이 이어 붙입니다.

검토한 내용과 발급받은 `analysisId`를 기존 수색카드 등록·수정 요청에 보냅니다. 수정을 다시 할 때는 새 ID를 받습니다. 직접 입력한 카드도 저장 후 [후보 비교](matching-recovery.md#비교-상태) 대상입니다.

## 사진 분석 동의

- 일반 분석, 직접 입력, 분석 결과 조회 응답의 `result.photoAnalysisConsentSupported`는 `true`입니다. 이 값은 서버가 동의 설정을 처리할 수 있음을 뜻합니다. 필드가 없는 이전 서버에는 미동의 사진을 포함한 카드 저장을 요청하지 않습니다.
- 입력 분석(`POST /api/v1/search-card-analyses`)과 카드 등록·수정(`POST /api/v1/search-cards`, `PATCH /api/v1/search-cards/{searchCardId}`)은 각각 선택 필드 `photoAnalysisConsent`를 받습니다. JSON 불리언 `true`로 명시한 요청에만 동의가 적용됩니다. 생략, `null`, `false`는 미동의입니다. 숫자나 문자열은 `COMMON4001`로 거절합니다.
- 미동의 상태에서도 사진을 카드에 보관할 수 있습니다. 일반 분석 요청에서 받은 사진 ID는 소유권 검사 후 AI 요청에서 제외합니다. 사진 URL도 만들지 않습니다. 직접 입력은 동의 여부와 무관하게 AI를 호출하지 않습니다.
- 카드 등록·수정 시 보낸 동의만 V16의 `search_card.photo_analysis_consent`에 저장합니다. 기존 카드는 기본 미동의이며 카드 상세(`GET /api/v1/search-cards/{searchCardId}`)의 `photoAnalysisConsent`로 확인합니다. 최종 사진이 없으면 항상 미동의이며 사진 삭제 API로 마지막 사진을 삭제해도 동의를 해제합니다.
- [등록 후 사진 비교](local-ai.md#사진-처리-기준)를 켜도 미동의 카드에서는 사용자 사진을 읽지 않습니다. 공개 습득물 사진과 카드 설명은 비교할 수 있습니다. 카드 수정 시 동의를 해제하면 새로 계산하는 후보와 이후 비교에서 사용자 사진을 제외합니다.

## 수정 중 변경 충돌 방지

1. 수색카드 상세의 `result.analysis.analysisId`는 지금 카드에 연결된 분석 ID입니다. 수정을 시작할 때 이 값을 보관합니다.
2. 새로 받은 분석 ID를 PATCH의 `analysisId`에, 수정을 시작할 때의 ID를 `expectedAnalysisId`에 보냅니다. `expectedAnalysisId`는 양수입니다. 이전 클라이언트와 호환하기 위해 생략 또는 `null`은 허용하지만, 이 경우 동시 수정 충돌은 검사하지 않습니다.
3. BE는 카드 잠금과 소유권 확인 후 두 버전을 비교합니다. 다른 기기나 탭에서 먼저 저장해 기존 분석 ID가 달라졌다면 사진, 동의, 카드 내용을 변경하지 않고 HTTP 409(`COMMON4091`)를 반환합니다. 최신 카드를 다시 불러온 뒤 사용자가 변경 내용을 확인하고 저장해야 합니다.
4. 사진 분석에 새로 동의할 때는 `photoAnalysisConsent`를 `true`로 보내고 최종 사진 목록을 `imageIds`에 명시합니다. `imageIds`가 없거나 `null`이면 사진을 유지하고, `true`를 보내도 이미 동의한 카드에 사진이 남아 있을 때만 그 동의를 유지합니다. 동의 필드가 없거나 `false`, `null`이면 동의를 해제합니다. 빈 사진 목록은 사진을 모두 삭제하고 동의도 해제합니다.

## AI 분석 역할 분리

아래는 BE와 AI 서버 사이의 내부 계약입니다. FE는 내부 API를 직접 호출하지 않습니다.

- BE: 사용자 인증, 요청 검증, 이미지 소유권 확인, 동의한 경우에만 Presigned URL 생성, 결과 저장
- AI: 입력 내용 정리, 재질 제안, 표준 분석 JSON 생성

AI 서버는 실제 실행 구성을 `modelVersion`으로 식별합니다. 현재 `text-rules-v1`은
입력한 글만 처리합니다. 등록 전 분석과 후보 순위 계산은 별개입니다.

## 분석 요청

```http
POST /internal/v1/search-card-analyses
Content-Type: application/json
```

```json
{
  "category": "WALLET",
  "itemName": "남색 카드지갑",
  "colors": ["NAVY"],
  "brand": null,
  "featureDescription": "가죽 소재, 앞면 중앙에 은색 로고가 있어요.",
  "images": [
    {
      "imageId": 501,
      "imageUrl": "https://private-bucket.example/presigned-url",
      "imageType": "ACTUAL"
    }
  ],
  "lostDate": "2026-08-17",
  "lostStartTime": "18:00:00",
  "lostEndTime": "20:00:00",
  "lostLocation": {
    "placeName": "판교역",
    "address": "경기도 성남시 분당구 판교역로 166",
    "latitude": 37.3947,
    "longitude": 127.1112,
    "description": null
  }
}
```

사진은 선택 사항이며 사진이 없거나 미동의 시 `images`는 빈 배열입니다. `imageUrl`은
비공개 S3 객체를 읽을 수 있는 1시간 Presigned URL입니다. 현재 분석 서버는
사진을 내려받지 않으며 URL을 로그나 영구 저장소에 남기지 않습니다.

`imageType`은 사용자가 직접 촬영한 사진인 `ACTUAL` 또는 동일 제품 참고 사진인
`REFERENCE`입니다.

## 성공 응답

```json
{
  "category": "WALLET",
  "itemName": "남색 카드지갑",
  "colors": ["NAVY"],
  "brand": null,
  "materials": ["가죽"],
  "ocrText": null,
  "features": ["가죽 소재, 앞면 중앙에 은색 로고가 있어요."],
  "modelVersion": "text-rules-v1"
}
```

필수 문자열인 `category`, `itemName`, `modelVersion`은 공백일 수 없습니다.
`colors`, `materials`, `features`는 값이 없더라도 빈 배열로 반환하며 `null`을
반환하지 않습니다. `brand`와 `ocrText`만 `null`을 허용합니다.

`text-rules-v1`의 `features`는 긴 설명을 UTF-16 기준 최대 500단위씩 나눈
배열입니다. 구분자 없이 순서대로 이어 붙입니다. BE는 분석 결과와 사용자가
확인한 카드 내용을 따로 저장합니다. 사용자가 수정한 값이 카드에 반영됩니다.

## 오류 처리

- AI 서버가 `503`을 반환하거나 연결·읽기 시간 초과가 발생하면 BE는 `AI5031`을 반환합니다.
- 그 밖의 AI 오류, 역직렬화 실패, 계약에 맞지 않는 응답은 BE가 `AI5021`로 변환합니다.
- BE는 실패한 분석 결과를 DB에 저장하지 않습니다.

현재 BE 연결 제한은 연결 3초, 전체 응답 대기 30초입니다. 모델 처리 시간이
30초를 안정적으로 넘는다면 동기식 외부 API를 비동기 작업 방식으로 변경하는
별도 계약이 필요합니다.
