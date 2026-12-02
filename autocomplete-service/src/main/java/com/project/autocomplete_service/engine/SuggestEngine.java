package com.project.autocomplete_service.engine;

import java.time.Instant;
import java.util.List;

/**
 * 자동완성 엔진 하나 — Trie(전용 Redis) 또는 ES(completion). 두 엔진은 같은 입력 · 같은 정규화로 만들고 같은 입구로 답한다
 * (docs/105 §14-1) — 비교가 엔진 차이만 재게.
 *
 * <p>{@link #suggest} 는 닿지 못하면 예외를 던진다 — 빈 제안으로 바꾸는 것은 컨트롤러 한 곳(다른 엔진으로 넘기지 않는다:
 * 넘기면 비교가 섞인다).
 *
 * <p>[JA] 自動補完エンジン一つ。届かなければ例外 — 空の提案に変えるのはコントローラ一か所(別エンジンへは回さない)。
 */
public interface SuggestEngine {

    /** 지표 · 머리 {@code X-Suggest-Engine} · 플래그 변형의 이름. [JA] 指標 · ヘッダー X-Suggest-Engine · フラグ変形の名前。 */
    String name();

    /** 쓸 수 있는 배포인가(설정). false 면 플래그가 골라도 다른 엔진으로. [JA] 使える配備か(設定)。false ならフラグが選んでも別のエンジンへ。 */
    boolean deployed();

    /** {@code prefix} 는 이미 정규화된 모양. 무게 순서로 최대 {@code limit} 개. [JA] prefix は正規化済みの形。重み順で最大 limit 個。 */
    List<String> suggest(String prefix, int limit);

    /** 지금 세대 — 없으면 null(빈 엔진 · 닿지 못함). [JA] 今の世代 — なければ null(空のエンジン · 届かない)。 */
    Generation current();

    /** 새 세대를 만들고 한 번에 바꾼다. 실패하면 지금 세대를 그대로 둔다. [JA] 新しい世代を作って一度に切り替える。失敗したら今の世代をそのまま残す。 */
    Generation build(PrefixTable table, String version);

    /** 세대 — 어느 원본(version)으로 언제 만들었나. [JA] 世代 — どの元データ(version)でいつ作ったか。 */
    record Generation(String id, String version, Instant builtAt, int terms) {
    }
}
