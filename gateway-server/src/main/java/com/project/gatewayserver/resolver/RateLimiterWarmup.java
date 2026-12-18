package com.project.gatewayserver.resolver;

import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * 유입 제한(RequestRateLimiter)의 Redis 경로를 기동 때 한 번 데운다 — 첫 손님 요청이 연결 · 인증 · 스크립트 적재를 떠안지 않게.
 *
 * <h3>왜</h3>
 *
 * <p>Redis 명령 타임아웃은 500ms 이고(B-84 — 기본 60초면 Redis 가 잠깐 끊겨도 모든 요청이 멈춘다), 넘으면 RedisRateLimiter 는
 * 요청을 <b>통과</b>시킨다(fail-open). 그런데 막 뜬 게이트웨이의 첫 명령들은 Redis 연결 · AUTH · 스크립트 적재(EVALSHA 가
 * NOSCRIPT → EVAL)를 함께 치르고, 그 동안 들어온 요청은 줄을 선다 — 첫 명령들이 상한을 넘으면 모두 통과해, 배포 · 재시작 직후 몇 초
 * 동안 제한이 없다(배포 스모크의 429 확인도 실패해 자동 복귀한다).
 *
 * <h3>어떻게</h3>
 *
 * <p>{@link ApplicationRunner} 는 준비 상태(readiness)가 ACCEPTING_TRAFFIC 이 되기 <b>전</b>에 돈다. 여기서 유입 제한과 같은 스크립트를
 * 손님 키와 겹치지 않는 키로 한 번 실행한다 — 연결이 열리고 스크립트가 Redis 에 올라간 뒤에야 프로브가 통과한다.
 * Redis 에 닿지 못하면 경고만 남기고 뜬다(fail-open — 게이트웨이가 Redis 때문에 뜨지 못하는 것이 더 나쁘다).
 *
 * <p>[JA] 流入制限(RequestRateLimiter)の Redis 経路を起動時に一度温める — 最初の客のリクエストが接続 · 認証 · スクリプト読み込みを背負わないように。
 *
 * <h3>[JA] なぜ</h3>
 *
 * <p>[JA] Redis コマンドのタイムアウトは 500ms で(B-84 — 既定の 60 秒だと Redis が一瞬切れてもすべてのリクエストが止まる)、超えると RedisRateLimiter は
 * リクエストを<b>通過</b>させる(fail-open)。ところが起動したばかりのゲートウェイの最初のコマンド群は Redis 接続 · AUTH · スクリプト読み込み(EVALSHA が
 * NOSCRIPT → EVAL)を一緒にこなし、その間に入ったリクエストは列に並ぶ。2026-10-24 の本番デプロイでスモーク 3 番(同時 70 発)が
 * 429 を一つも受けずデプロイが自動復帰した — 全サービスが一斉に起動した単一ノードで最初のコマンド群が上限を超え、すべて通過した。
 * 同じことはデプロイ · 再起動直後の実際の客にも起きる(その数秒間は制限がない)。
 *
 * <h3>[JA] どうやって</h3>
 *
 * <p>[JA] {@link ApplicationRunner} は準備状態(readiness)が ACCEPTING_TRAFFIC になる<b>前</b>に動く。ここで流入制限と同じスクリプトを
 * 客のキーと重ならないキーで一度実行する — 接続が開きスクリプトが Redis に載った後で初めてプローブが通る。
 * Redis に届かなければ警告だけ残して起動する(以前と同じ fail-open — ゲートウェイが Redis のせいで起動できない方が悪い)。
 *
 * <p>[JA] 流入制限の Redis 経路を起動時に一度温める。タイムアウト 500ms を超えると制限は通過(fail-open)になり、起動直後の最初の
 * コマンド(接続 · AUTH · スクリプト読み込み)が上限を超えて、2026-10-24 の本番スモークで 429 が一つも出ず自動復帰した。
 * ApplicationRunner は readiness より前に動く。Redis に届かなければ警告だけで起動する。
 *
 * <p>[JA] 流入制限の Redis 経路を起動時に一度温める。タイムアウト 500ms を超えると制限は通過(fail-open)になり、起動直後の最初の
 * コマンド(接続 · AUTH · スクリプト読み込み)が上限を超えると、配備直後の数秒間は制限がない(スモークの 429 確認も失敗する)。
 * ApplicationRunner は readiness より前に動く。Redis に届かなければ警告だけで起動する。
 */
@Configuration(proxyBeanMethods = false)
public class RateLimiterWarmup {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterWarmup.class);

    /** 손님 버킷(`request_rate_limiter.{user:…}` · `{ip:…}`)과 겹치지 않는 키. 수명은 스크립트가 정한다(몇 초). */
    // [JA] 客のバケット(`request_rate_limiter.{user:…}` · `{ip:…}`)と重ならないキー。寿命はスクリプトが決める(数秒)。
    static final List<String> KEYS = List.of(
            "request_rate_limiter.{gateway-warmup}.tokens",
            "request_rate_limiter.{gateway-warmup}.timestamp");

    /** 유입 제한이 쓰는 Redis 를 데운다 — 전용 Redis 가 있으면 그것(RateLimiterRedisConfig), 없으면 공용. [JA] 専用があればそれを温める。 */
    @Bean
    ApplicationRunner rateLimiterRedisWarmup(ReactiveStringRedisTemplate redis,
            ObjectProvider<RateLimiterRedisConfig.DedicatedRedis> dedicated,
            @Qualifier(RateLimiterScriptConfig.SCRIPT_BEAN) RedisScript<List<Long>> script,
            @Value("${gateway.rate-limiter.warmup-timeout:15s}") Duration timeout) {
        RateLimiterRedisConfig.DedicatedRedis own = dedicated.getIfAvailable();
        if (own != null) {
            log.info("유입 제한은 전용 Redis({}) — 로그인 해제 확인은 공용 Redis", own.host());
        }
        ReactiveStringRedisTemplate target = own != null ? own.template() : redis;
        return args -> warm(target, script, timeout);
    }

    static boolean warm(ReactiveStringRedisTemplate redis, RedisScript<List<Long>> script, Duration timeout) {
        long started = System.nanoTime();
        try {
            // 인자는 RedisRateLimiter 와 같은 모양(보충 · 용량 · 지금(빈 값 → Redis TIME) · 요청 토큰)
            // [JA] 引数は RedisRateLimiter と同じ形(補充 · 容量 · 現在(空値 → Redis TIME) · 要求トークン)
            redis.execute(script, KEYS, List.of("1", "1", "", "1")).blockLast(timeout);
            log.info("유입 제한 Redis 데우기 끝 — {}ms", (System.nanoTime() - started) / 1_000_000);
            return true;
        } catch (RuntimeException e) {
            log.warn("유입 제한 Redis 데우기 실패 — 그대로 뜬다(Redis 에 닿을 때까지 유입 제한은 통과): {}", e.getClass().getSimpleName());
            return false;
        }
    }
}
