package com.project.catalog_service.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * 합성 상품의 재고를 매일 채운다(docs/133 §5-4) — 합성 고객 여정이 전날 사 간 만큼을 실행(21:00 UTC) 전에 되돌린다.
 *
 * <p>진짜 상품은 건드리지 않는다 — 질의가 {@code synthetic} 인 상품만 고른다({@code ProductRepository.restockSynthetic}).
 * 수량을 '더하기' 가 아니라 '맞추기' 라 파드마다 돌아도 · 두 번 돌아도 같다(잠금 · 임대가 필요 없다).
 * 스위치 {@code SYNTHETIC_JOURNEY_ENABLED} 가 꺼져 있으면 아무 일도 하지 않는다.
 *
 * <p>[JA] 合成商品の在庫を毎日補充する — 合成顧客の旅が前日に買った分を実行(21:00 UTC)前に戻す。本物の商品には触れない。
 * 数量を「足す」のではなく「揃える」ので、Pod ごとに回っても二度回っても同じ。スイッチが切れていれば何もしない。
 */
@Slf4j
@Component
public class SyntheticRestockJob {

    private final ProductService products;
    private final boolean enabled;
    private final int quantity;

    public SyntheticRestockJob(ProductService products,
            @Value("${SYNTHETIC_JOURNEY_ENABLED:false}") boolean enabled,
            @Value("${catalog.synthetic.restock.quantity:100}") int quantity) {
        this.products = products;
        this.enabled = enabled;
        this.quantity = quantity;
    }

    @Scheduled(cron = "${catalog.synthetic.restock.cron:0 45 20 * * *}", zone = "UTC")
    public void run() {
        if (!enabled) {
            return;
        }
        try {
            products.restockSynthetic(quantity);
        } catch (RuntimeException e) {
            // 다음 날 다시 돈다 — 그날의 합성 주문이 품절로 끝날 뿐이다. [JA] 翌日また回る — その日の合成注文が品切れで終わるだけ。
            log.warn("합성 상품 재고 채우기 실패 — 다음 회차에 다시 한다: {}", e.toString());
        }
    }
}
