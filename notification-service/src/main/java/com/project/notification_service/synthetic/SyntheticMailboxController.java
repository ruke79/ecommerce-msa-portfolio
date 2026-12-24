package com.project.notification_service.synthetic;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.project.common.synthetic.SyntheticJourney;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 합성 우편함 읽기 — 매일 여정 실행기만(docs/133 §5-3). 실행기는 인증 전이라 로그인할 수 없고 서비스 인증서도 없어서, 게이트웨이의 공개 라우트
 * 하나로 들어와 비밀 열쇠({@code X-Synthetic-Key})로 열린다. 열쇠가 틀리거나 스위치가 꺼져 있으면 404 — 있는지조차 알려 주지 않는다.
 * [JA] 合成メールボックスの読み取り — 毎日のジャーニー実行器だけ。実行器は認証前でログインできずサービス証明書もないため、ゲートウェイの
 *      公開ルート一つから入り秘密のキーで開く。キーが違うかスイッチが切れていれば 404 — あることさえ知らせない。
 *
 * <p>손님용 API 가 아니라 명세(docs/api)에는 싣지 않는다 — {@code OpenApiSpecTest} 의 {@code staff}. [JA] 客向け API ではないので仕様には載せない。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class SyntheticMailboxController {

    static final String PATH = "/api/notifications/public/synthetic-mailbox";

    private final SyntheticMailbox mailbox;

    @GetMapping(PATH)
    public ResponseEntity<Map<String, List<SyntheticMailbox.Mail>>> read(@RequestParam("to") String to,
            @RequestHeader(value = SyntheticJourney.KEY_HEADER, required = false) String key) {
        if (!mailbox.keyMatches(key)) {
            log.warn("합성 우편함 — 열쇠가 맞지 않는 읽기를 거절");
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        if (!mailbox.accepts(to)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(Map.of("mails", mailbox.read(to)));
    }
}
