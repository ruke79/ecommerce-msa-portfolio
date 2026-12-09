-- 일본 택배사 셋 — 17TRACK 어댑터로 조회한다(docs/108 §8-1 · docs/110 §2 의 3 '일본 택배사 행').
-- [JA] 日本の宅配会社三つ — 17TRACK アダプタで照会する。
--
-- supports_tracking = true: 어댑터 빈(SeventeenTrackCarrierAdapter)이 늘 있다. 17TRACK 키가 없는 환경(지금 운영)에서는 조회가
-- '키 없음' 영구 실패로 물러서고 — 우체국과 같다 — 손님은 tracking_url 로 택배사 화면을 본다. 이름 열은 한국어 · 영어뿐이라
-- 손님 화면의 일본어 이름은 name_ko 를 client-text.ja.txt 로 옮긴다(ヤマト運輸 · 佐川急便 · 日本郵便).
-- 이 파일은 적용 뒤 고치지 않는다(체크섬) — 주소가 바뀌면 다음 버전에서 UPDATE.

INSERT INTO delivery.carrier (carrier_code, name_ko, name_en, tracking_url, active, supports_tracking)
VALUES
    ('YAMATO', '야마토운수', 'Yamato Transport',
     'https://toi.kuronekoyamato.co.jp/cgi-bin/tneko?number01={trackingNumber}', true, true),
    ('SAGAWA', '사가와급편', 'Sagawa Express',
     'https://k2k.sagawa-exp.co.jp/p/web/okurijosearch.do?okurijoNo={trackingNumber}', true, true),
    ('JAPAN_POST', '일본우편', 'Japan Post',
     'https://trackings.post.japanpost.jp/services/srv/search/direct?reqCodeNo1={trackingNumber}&locale=ja', true, true)
ON CONFLICT (carrier_code) DO NOTHING;
