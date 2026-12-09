package com.project.catalog_service.repository.jpa.data;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.model.Subcategory;
import java.util.List;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import java.util.Optional;

@Repository
public interface CategoryRepository extends JpaRepository<Category, Long> {

    // --- 비관적 잠금 적용 ---
    // 카테고리 정보가 수정되는 동안 다른 트랜잭션이 접근하지 못하도록 락을 겁니다.
    //@Lock(LockModeType.PESSIMISTIC_WRITE)
    // [JA] --- 悲観ロックの適用 ---
    //      カテゴリ情報が更新されている間、他のトランザクションがアクセスできないようロックをかける。
    Optional<Category> findById(Long id);

    // --- 낙관적 잠금 적용 ---
    //@Lock(LockModeType.OPTIMISTIC)
    // [JA] --- 楽観ロックの適用 ---
    public Optional<Category> findByCategoryName(String categoryName);

    // 기존 메서드들은 유지
    // [JA] 既存のメソッドはそのまま維持
    @Query("select categoryName from Category")
    public List<String> findAllCategoryNames();

    /** 모든 카테고리 id — 필터 메뉴 미리 채우기(FacetWarmer). [JA] 全カテゴリの id。 */
    @Query("select categoryId from Category order by categoryId")
    public List<Long> findAllCategoryIds();

    /** 이름 · id 전부 — 필터 메뉴가 이름으로 받은 카테고리를 번호로 바꾼다(SearchFilterFacets). [JA] 名前 · id すべて。 */
    @Query("select c.categoryName, c.categoryId from Category c")
    public List<Object[]> findAllNamesAndIds();

    @Query("select categoryId from Category where categoryName = :name")
    public Long findIdByCategoryName(@Param("name") String categoryName);

    // 상위 카테고리를 함께 읽는다(join fetch) — 부르는 쪽(CategoryController · HomeSectionService)이 s.getCategory().getCategoryName() 을
    // 트랜잭션 밖에서 읽는다. 🐛 예전 질의는 c 를 조인만 하고 s 만 골라 s.category 가 초기화 안 된 프록시였다 — open-in-view 가 켜져 있어
    // 요청 내내 세션이 살아 동작했다(2026-12-05 open-in-view 끔 — 그 상태로는 LazyInitializationException → 400).
    // [JA] 親カテゴリを join fetch で一緒に読む — 呼び出し側がトランザクション外で getCategoryName() を読む。
    @Query(value = "SELECT s FROM Subcategory s JOIN FETCH s.category c WHERE (:categoryId is null or c.categoryId = :categoryId)")
    public List<Subcategory> findSubCategoriesByCategoryId(@Param("categoryId") Long categoryId);
}