package com.project.catalog_service.batch;

import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.springframework.stereotype.Component;

/**
 * 일괄 등록의 id 대응표 — CSV 에 적힌 id → DB 가 만든 id (docs/42 §1.2).
 *
 * <p>CSV 의 뒤 파일은 앞 파일의 행을 <b>CSV 의 id</b> 로 가리킨다({@code products.csv} 의 {@code category_id} …). DB 의 id 는 IDENTITY 가
 * 만든다 — 두 값이 같은 것은 시퀀스가 1 에서 시작하고 앞 스텝이 한 줄도 건너뛰지 않았을 때뿐이다. 그래서 부모를 저장한 작성기가
 * 'CSV id → 실제 id' 를 여기 적고({@link #bindWritten}), 자식 프로세서는 {@link #resolve} 로 실제 id 를 찾는다.
 *
 * <ul>
 *   <li>프로세서가 만든 엔티티를 {@link #expect} 로 기억해 둔다 — 엔티티에는 CSV id 가 없고, id 는 저장(persist)해야 생긴다.</li>
 *   <li>대응표에 없는 CSV id 는 {@link IllegalArgumentException} — 건너뛰기 대상이다(ImportFaultTolerance). 건너뛴 부모를 가리키는
 *       행이 <b>다른 부모에 붙지 않고</b> 함께 건너뛰어진다.</li>
 *   <li>잡이 시작할 때 비운다. 메모리에만 있다 — 잡은 실행마다 새 인스턴스이고(time 파라미터) 스텝을 이어 하지 않는다. 표가 빈 채로
 *       자식 스텝이 돌면 모든 행이 건너뛰어져 상한을 넘고 스텝이 실패한다(조용히 틀리지 않는다).</li>
 * </ul>
 *
 * <p>[JA] 一括登録の id 対応表 — CSV の id → DB の作った id。親を保存したライターがここに書き、子のプロセッサーは resolve で実際の id を
 *      探す。表にない CSV id は IllegalArgumentException(スキップ対象)— 飛ばされた親を指す行は別の親に付かず、一緒に飛ばされる。
 */
@Component
public class ImportIdMap {

    /** 뒤 파일이 id 로 가리키는 다섯 종류. [JA] 後のファイルが id で指す五種類。 */
    public enum Kind { CATEGORY, SUBCATEGORY, PRODUCT, COLOR, SKU }

    private final Map<Kind, Map<Long, Long>> dbIds = Collections.synchronizedMap(new EnumMap<>(Kind.class));
    /** 프로세서가 만든 엔티티(같은 객체) → 그 행의 CSV id. 저장되면 옮겨 적고 지운다. */
    // [JA] プロセッサーが作ったエンティティ(同じオブジェクト) → その行の CSV id。保存されたら書き移して消す。
    private final Map<Object, Long> pending = Collections.synchronizedMap(new IdentityHashMap<>());

    public void clear() {
        dbIds.clear();
        pending.clear();
    }

    /** 프로세서 — 이 엔티티가 CSV 의 어느 행인지 기억한다. 엔티티를 그대로 돌려준다. */
    // [JA] プロセッサー — このエンティティが CSV のどの行かを覚える。エンティティをそのまま返す。
    public <T> T expect(Long csvId, T entity) {
        if (csvId != null && entity != null) {
            pending.put(entity, csvId);
        }
        return entity;
    }

    /** 작성기 — 저장된 엔티티들의 실제 id 를 적는다. id 가 없는(저장되지 않은) 것은 적지 않는다. */
    // [JA] ライター — 保存されたエンティティの実際の id を書く。id の無い(保存されていない)ものは書かない。
    public void bindWritten(Kind kind, Iterable<?> written, Function<Object, Long> idOf) {
        Map<Long, Long> table = dbIds.computeIfAbsent(kind, k -> new ConcurrentHashMap<>());
        for (Object entity : written) {
            Long csvId = pending.remove(entity);
            Long dbId = idOf.apply(entity);
            if (csvId != null && dbId != null) {
                table.put(csvId, dbId);
            }
        }
    }

    /**
     * 자식 프로세서 — CSV id 의 실제 id. 없으면 {@code Invalid <column>: <id>}(건너뛰기 대상).
     * [JA] 子のプロセッサー — CSV id の実際の id。無ければ Invalid <column>: <id>(スキップ対象)。
     */
    public Long resolve(Kind kind, Long csvId, String column) {
        Map<Long, Long> table = dbIds.get(kind);
        Long dbId = csvId == null || table == null ? null : table.get(csvId);
        if (dbId == null) {
            throw new IllegalArgumentException("Invalid " + column + ": " + csvId);
        }
        return dbId;
    }
}
