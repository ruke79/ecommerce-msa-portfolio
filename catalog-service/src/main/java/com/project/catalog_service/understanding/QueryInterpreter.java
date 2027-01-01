package com.project.catalog_service.understanding;

/** 검색어 하나를 바깥 모델에 묻는다 — 답은 검증하지 않은 JSON 글. 실패 · 시간 초과 · 잘린 답은 예외. [JA] 検索語を外部モデルに尋ねる。 */
public interface QueryInterpreter {

    /** 키가 있어 부를 수 있는가. [JA] 鍵があって呼べるか。 */
    boolean available();

    String interpret(String term);
}
