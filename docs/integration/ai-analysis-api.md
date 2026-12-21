# AI 수색카드 분석 내부 API 계약

BE와 AI 서버 사이에서 사용하는 내부 계약입니다. 외부 클라이언트는 이 API를
직접 호출하지 않습니다.

## 역할 분리

- BE: 사용자 인증, 요청 검증, 이미지 소유권 확인, Presigned URL 생성, 결과 저장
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

사진은 선택 사항이며 사진이 없으면 `images`는 빈 배열입니다. `imageUrl`은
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
