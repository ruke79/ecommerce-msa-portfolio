package com.project.catalog_service.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.batch.ImportIdMap.Kind;
import com.project.catalog_service.batch.processor.CategoryItemProcessor;
import com.project.catalog_service.batch.processor.ProductItemProcessor;
import com.project.catalog_service.dto.data.CategoryCsvDto;
import com.project.catalog_service.dto.data.ProductCsvDto;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;

/**
 * 일괄 등록의 부모 찾기 — CSV 에 적힌 id 가 DB 가 만든 id 와 같다고 가정하지 않는다(docs/42 §1.2).
 *
 * <p>🐛 예전: 프로세서가 CSV 의 {@code category_id} 를 그대로 {@code findById} 에 넘겼다. 두 값이 맞는 것은 시퀀스가 1 에서 시작하고
 * 앞 스텝이 <b>한 줄도 건너뛰지 않았을 때</b>뿐이다. 내결함성(건너뛰기)이 들어온 뒤로는 앞 스텝의 한 줄이 건너뛰어지면 그 뒤의 모든
 * id 가 하나씩 밀려, 뒤 스텝의 행이 <b>엉뚱한 부모에 조용히 붙었다</b>(오류 없음).
 *
 * <p>[JA] 一括登録の親探し — CSV の id が DB の作った id と同じだと仮定しない。以前は前のステップで一行が飛ばされると、その後の id が
 *      一つずつずれ、後のステップの行が違う親に黙って付いた。
 */
@DisplayName("일괄 등록 — CSV id 는 대응표로 실제 id 를 찾는다(시퀀스 시작 · 건너뛴 줄과 무관)")
class ImportIdMapTest {

    private final ImportIdMap ids = new ImportIdMap();
    private final Map<Long, Category> categoryTable = new HashMap<>();
    private final CategoryRepository categoryRepository = mock(CategoryRepository.class);
    private long sequence;

    private void givenSequenceStartsAt(long first) {
        sequence = first - 1;
        when(categoryRepository.findById(anyLong()))
                .thenAnswer(call -> Optional.ofNullable(categoryTable.get(call.<Long>getArgument(0))));
    }

    private static CategoryCsvDto categoryRow(long csvId, String name) {
        CategoryCsvDto row = new CategoryCsvDto();
        row.setCategory_id(csvId);
        row.setCategory_name(name);
        row.setSlug(name);
        return row;
    }

    /** 카테고리 스텝 한 청크 — 프로세서가 만들고, 작성기가 저장해 id 가 생기고, 대응표에 적는다. */
    // [JA] カテゴリステップの一チャンク — プロセッサーが作り、ライターが保存して id が生まれ、対応表に書く。
    private void importCategories(CategoryCsvDto... rows) throws Exception {
        CategoryItemProcessor processor = new CategoryItemProcessor(ids);
        List<Category> written = new ArrayList<>();
        for (CategoryCsvDto row : rows) {
            Category category = processor.process(row);
            category.setCategoryId(++sequence);          // persist 가 하는 일 [JA] persist がすること
            categoryTable.put(category.getCategoryId(), category);
            written.add(category);
        }
        ids.bindWritten(Kind.CATEGORY, written, c -> ((Category) c).getCategoryId());
    }

    private Product importProduct(long csvCategoryId) throws Exception {
        ProductCsvDto row = new ProductCsvDto();
        row.setProduct_id(1L);
        row.setName("상품");
        row.setSlug("p");
        row.setCategory_id(csvCategoryId);
        row.setShipping("0");
        row.setRating(4.0f);
        return new ProductItemProcessor(categoryRepository, ids).process(row);
    }

    @Test
    @DisplayName("🔴 앞 스텝이 한 줄을 건너뛰어도 뒤 행은 CSV 가 가리킨 그 부모에 붙는다(예전: 하나 밀린 엉뚱한 부모)")
    void aSkippedParentRowDoesNotShiftLaterReferences() throws Exception {
        givenSequenceStartsAt(1);
        // CSV: 1 fashion, 2 (읽지 못해 건너뜀), 3 food, 4 books → DB id: fashion=1, food=2, books=3
        // [JA] CSV: 1 fashion、2(読めずに飛ばされた)、3 food、4 books → DB id: fashion=1、food=2、books=3
        importCategories(categoryRow(1, "fashion"), categoryRow(3, "food"), categoryRow(4, "books"));

        assertThat(importProduct(3).getCategory().getCategoryName()).as("CSV 의 3 은 food — DB id 3(books)가 아니다").isEqualTo("food");
        assertThat(importProduct(4).getCategory().getCategoryName()).isEqualTo("books");
        assertThatThrownBy(() -> importProduct(2)).as("건너뛴 부모를 가리키는 행은 건너뛴다(IllegalArgumentException — 건너뛰기 대상)")
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid category_id: 2");
    }

    @Test
    @DisplayName("🔴 시퀀스가 1 에서 시작하지 않아도(행만 지웠거나 먼저 하나 만들었어도) 등록된다(예전: Invalid category_id: 1)")
    void theSequenceDoesNotHaveToStartAtOne() throws Exception {
        givenSequenceStartsAt(101);
        importCategories(categoryRow(1, "fashion"), categoryRow(2, "food"));

        Product product = importProduct(2);
        assertThat(product.getCategory().getCategoryName()).isEqualTo("food");
        assertThat(product.getCategory().getCategoryId()).isEqualTo(102L);
    }

    @Test
    @DisplayName("🔴 종류가 다르면 섞이지 않는다 · 새 실행은 앞 실행의 대응표를 쓰지 않는다 · 저장되지 않은 것은 적지 않는다")
    void kindsAreSeparateAndARunStartsEmpty() throws Exception {
        givenSequenceStartsAt(1);
        importCategories(categoryRow(7, "fashion"));
        assertThat(ids.resolve(Kind.CATEGORY, 7L, "category_id")).isEqualTo(1L);
        assertThatThrownBy(() -> ids.resolve(Kind.PRODUCT, 7L, "product_id"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid product_id: 7");
        assertThatThrownBy(() -> ids.resolve(Kind.CATEGORY, null, "category_id")).isInstanceOf(IllegalArgumentException.class);

        Category neverWritten = new CategoryItemProcessor(ids).process(categoryRow(8, "실패한 청크"));
        ids.bindWritten(Kind.CATEGORY, List.of(neverWritten), c -> ((Category) c).getCategoryId());   // id 가 없다 [JA] id が無い
        assertThatThrownBy(() -> ids.resolve(Kind.CATEGORY, 8L, "category_id")).isInstanceOf(IllegalArgumentException.class);

        ids.clear();
        assertThatThrownBy(() -> ids.resolve(Kind.CATEGORY, 7L, "category_id")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("🔴 가드 — 프로세서는 CSV id 를 findById 에 그대로 넘기지 않는다 · 부모 다섯 종류의 작성기는 대응표에 적는다 · 잡은 시작 때 비운다")
    void processorsNeverLookUpByTheCsvIdDirectly() throws Exception {
        Path cwd = Path.of("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("catalog-service") ? cwd : cwd.resolve("catalog-service");
        Path batch = root.resolve("src/main/java/com/project/catalog_service/batch");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(batch.resolve("processor"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                if (Pattern.compile("findById\\(\\s*item\\.").matcher(src).find()) {
                    offenders.add(file.getFileName().toString());
                }
            }
        }
        assertThat(offenders).as("findById(item.get…_id()) — CSV id 는 ids.resolve(…) 를 거친다").isEmpty();

        String config = Files.readString(batch.resolve("config/BatchConfig.java"));
        for (Kind kind : Kind.values()) {
            assertThat(config).as(kind + " 작성기").contains("createJpaWriter(ImportIdMap.Kind." + kind + ",");
        }
        assertThat(config).as("잡 시작 때 대응표를 비운다").containsPattern("beforeJob\\([^)]*\\)\\s*\\{\\s*importIdMap\\.clear\\(\\);");
    }
}
