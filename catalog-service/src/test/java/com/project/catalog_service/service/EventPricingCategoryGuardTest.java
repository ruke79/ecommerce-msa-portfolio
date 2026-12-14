package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.mapper.ProductMapper;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.model.Product;
import com.project.common.dto.ProductDto;

/**
 * 가드 — {@link EventPricing} 이 카테고리를 상품으로 펼치지 않으므로, <b>부르는 쪽이 카테고리를 반드시 넘겨야 한다</b>.
 *
 * <p>넘기지 않아도 컴파일은 되고 예외도 나지 않는다 — 카테고리 기획전의 할인만 <b>조용히</b> 빠진다. 관리자는 기획전을 걸었는데
 * 고객은 정가를 본다. 그것이 이 설계에서 생길 수 있는 유일한 사고라, 율을 얻는 네 갈래(화면 DTO · 결제 금액 · 검색 색인 ·
 * 가격 필터)가 모두 카테고리를 쥐고 있는지를 여기서 고정한다.
 *
 * <p>[JA] ガード — EventPricing はカテゴリを商品に展開しないので、呼ぶ側が必ずカテゴリを渡す。渡さなくてもコンパイルは通り、
 * カテゴリ企画展の割引だけが黙って抜ける。
 */
@DisplayName("가드 — 기획전 할인은 카테고리를 넘겨야 걸린다")
class EventPricingCategoryGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("catalog-service") ? cwd.getParent() : cwd;
    }

    private static String read(String relative) throws IOException {
        return Files.readString(repoRoot().resolve(relative));
    }

    private static final String CATALOG = "catalog-service/src/main/java/com/project/catalog_service/";

    /**
     * 🔴 {@code apply(dto)} 는 DTO 의 카테고리에서 id 를 얻는다 — 매퍼가 그것을 채우지 않으면 모든 카테고리 기획전이 조용히
     * 빠진다. {@code Product.category} 는 {@code nullable=false} 라 엔티티에는 늘 있다.
     * [JA] 🔴 apply(dto) は DTO のカテゴリから id を得る — マッパーが埋めなければ全部黙って抜ける。
     */
    @Test
    @DisplayName("🔴 ProductMapper.toDto 는 카테고리를 채운다 — apply 가 그 id 로 율을 고른다")
    void mapperFillsTheCategory() {
        Product product = Product.builder()
                .productId(42L)
                .category(Category.builder().categoryId(16L).categoryName("fashion").build())
                .build();

        ProductDto dto = ProductMapper.toDto(product);

        assertThat(dto.getCategory()).as("카테고리가 비면 카테고리 기획전이 조용히 빠진다").isNotNull();
        assertThat(dto.getCategory().getId()).isEqualTo("16");
    }

    /**
     * 🔴 할인을 얹는 다섯 자리가 모두 {@code ProductMapper.toDto} 를 거친다. 다른 경로로 만든 DTO 를 넘기면 카테고리가 없을 수
     * 있다 — 그때는 상품 지정 할인만 걸린다.
     * [JA] 🔴 割引を載せる五か所がすべて ProductMapper.toDto を経由する。
     */
    @Test
    @DisplayName("🔴 eventPricing.apply 에 넘기는 DTO 는 모두 ProductMapper.toDto 가 만든 것")
    void everyApplyCallSiteUsesTheMapper() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String file : List.of("service/ProductService.java", "service/SearchService.java")) {
            String text = read(CATALOG + file);
            Matcher m = Pattern.compile("eventPricing\\.apply\\(([^;]*);", Pattern.DOTALL).matcher(text);
            while (m.find()) {
                String argument = m.group(1);
                // ProductMapper 를 직접 쓰거나, 그 매퍼만 쓰는 ProductResponse.getContents() 에서 온다.
                // [JA] ProductMapper を直接使うか、そのマッパーだけを使う ProductResponse.getContents() から来る。
                if (!argument.contains("ProductMapper") && !argument.contains("getContents()")) {
                    offenders.add(file + ": " + argument.replaceAll("\\s+", " ").trim());
                }
            }
        }
        assertThat(offenders)
                .as("카테고리를 채우지 않는 DTO 를 넘기면 카테고리 기획전이 조용히 빠진다 — 매퍼를 거치게 하거나 이 가드를 고친다")
                .isEmpty();
    }

    /**
     * 🔴 {@code ProductResponse.getContents()} 가 매퍼를 쓴다는 것이 위 가드의 전제다. 다른 변환으로 바뀌면 전제가 깨진다.
     * [JA] 🔴 ProductResponse.getContents() がマッパーを使うことが上のガードの前提。
     */
    @Test
    @DisplayName("🔴 ProductResponse.getContents() 도 ProductMapper 로 만든다 — 위 가드의 전제")
    void productResponseUsesTheMapper() throws IOException {
        String text = read(CATALOG + "dto/response/ProductResponse.java");

        assertThat(text).contains("ProductMapper::toDto");
    }

    /**
     * 🔴 결제 금액을 정하는 자리({@code ProductService.convertToDto})도 카테고리를 넘긴다. 여기만 빠지면 상세 화면과 결제 금액이
     * 어긋난다 — 화면은 DTO 경로로 할인을 받고 결제는 받지 못한다.
     * [JA] 🔴 決済金額を決める場所もカテゴリを渡す。ここだけ抜けると画面と決済が食い違う。
     */
    @Test
    @DisplayName("🔴 effectiveDiscount 를 부르는 곳은 카테고리를 함께 넘긴다")
    void effectiveDiscountCallSitesPassTheCategory() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String file : List.of("service/ProductService.java", "service/SearchService.java")) {
            String text = read(CATALOG + file);
            for (String arguments : argumentsOf(text, "effectiveDiscount(")) {
                // 인자 셋 — productId, categoryId, baseDiscount.
                // [JA] 引数は三つ — productId, categoryId, baseDiscount。
                if (countTopLevelArguments(arguments) != 3) {
                    offenders.add(file + ": effectiveDiscount(" + arguments + ")");
                }
            }
        }
        assertThat(offenders)
                .as("카테고리를 넘기지 않으면 카테고리 기획전의 할인이 조용히 빠진다")
                .isEmpty();
    }

    /**
     * {@code call} 뒤의 인자 문자열들 — 괄호 균형을 세어 닫는 괄호를 찾는다.
     *
     * <p>⚠️ {@code effectiveDiscount\(([^;]*?)\)} 같은 정규식은 쓸 수 없다. 인자 안에 중첩 호출이 있으면
     * ({@code product.getProductId()}) 그 호출의 닫는 괄호에서 멈춰, 인자를 하나로 세고 가드가 <b>멀쩡한 코드를</b>
     * 걸어 버린다(2026-12-14 실제로 그렇게 걸렸다).
     * [JA] ⚠️ 正規表現では入れ子の括弧で止まり、正しいコードを誤検知する。括弧の釣り合いを数える。
     */
    private static List<String> argumentsOf(String text, String call) {
        List<String> found = new ArrayList<>();
        int at = text.indexOf(call);
        while (at >= 0) {
            int depth = 0;
            int from = at + call.length();
            for (int i = from; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    if (depth == 0) {
                        found.add(text.substring(from, i));
                        break;
                    }
                    depth--;
                }
            }
            at = text.indexOf(call, from);
        }
        return found;
    }

    /** 깊이 0 의 쉼표로 센 인자 수. */
    // [JA] 深さ 0 のカンマで数えた引数の数。
    private static int countTopLevelArguments(String arguments) {
        if (arguments.isBlank()) {
            return 0;
        }
        int depth = 0;
        int count = 1;
        for (char c : arguments.toCharArray()) {
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * 🔴 율을 고르는 곳은 {@code Rules.rateOf} 하나다. 검색 색인이 같은 규칙을 따로 구현하면 색인된 화면 가격과 실제 화면
     * 가격이 달라져, 가격 띠 필터가 "있다고 나오는데 열면 없는" 상품을 만든다.
     * [JA] 🔴 率を選ぶ場所は Rules.rateOf 一つ。別に実装すると索引と画面の価格が食い違う。
     */
    @Test
    @DisplayName("🔴 색인도 Rules.rateOf 에 위임한다 — 율을 두 곳에서 고르지 않는다")
    void indexingDelegatesToRateOf() throws IOException {
        String text = read(CATALOG + "search/SearchDocuments.java");

        assertThat(text).as("SearchDocuments.rateOf 는 위임만 한다").contains("rules.rateOf(productId, categoryId)");
        assertThat(text).as("같은 규칙을 따로 구현하지 않는다 — 규칙 맵을 직접 뒤지지 않는다")
                .doesNotContain("rules.products().get(").doesNotContain("rules.categories().get(");
    }
}
