package com.project.catalog_service.controller;

import com.project.common.audit.AdminAudited;
import com.project.common.synthetic.SyntheticJourney;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.project.common.exception.ClientMessage;

import java.io.IOException;
import java.io.ObjectInputFilter.Status;
import java.util.ArrayList;
import java.util.List;

import com.project.catalog_service.service.RatingBatchService;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.project.common.constants.StatusMessages;
import com.project.common.dto.ProductColorDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductInfoDto;
import com.project.common.dto.catalog.request.CartProductInfoRequest;
import com.project.common.dto.catalog.request.ProductAddRequest;
import com.project.common.dto.catalog.request.ProductRequest;
import com.project.common.response.MessageResponse;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.service.ProductImportService;
import com.project.catalog_service.service.ProductService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/api")
public class ProductController {

    private final ProductService productService;
    private final com.project.catalog_service.service.RatingBatchService ratingBatchService;
    private final ProductImportService productImportService;
    /** 손님에게 보이는 남은 수량에서 결제 전 예약을 뺀다(docs/59 §5). 관리자 목록·편집에는 쓰지 않는다. */
    // [JA] 客に見える残数から決済前の予約を引く(docs/59 §5)。管理者の一覧・編集には使わない。
    private final com.project.catalog_service.service.StockAvailability stockAvailability;

    /**
     * CSV 일괄 등록 — 옛 경로.
     *
     * <p>{@link ProductImportService} 가 비동기로 돌리고 중복을 막는다(요청 스레드에서 돌리면 게이트웨이
     * 타임아웃에 먼저 걸려, 관리자가 다시 눌러 상품을 두 벌 만든다).
     *
     * <p>진행 상황은 {@code GET /api/content/admin/product-import} 로 묻는다.
     * 새 화면은 그쪽(관리자 접두사 아래)을 쓰고, 이 경로는 기존 호출자를 위해 남긴다.
     *
     * <p>[JA] CSV 一括登録 — 旧パス。
     *      以前はここで {@code jobLauncher.run} をリクエストスレッドでそのまま回していた。
     *      Boot 既定のランチャーは同期なので応答はジョブが終わってから出て、画像 60 枚を上げるこのジョブは
     *      ゲートウェイのタイムアウトに先にかかった — 管理者は 504 を見てもう一度押し、商品を
     *      2 組作った。今は {@link ProductImportService} が非同期で回し、重複を防ぐ。
     *      進捗は {@code GET /api/content/admin/product-import} で問い合わせる。
     *      新しい画面はそちら(管理者接頭辞の下)を使い、このパスは既存の呼び出し元のために残す。
     */
    @PostMapping("/products/load")
    @AdminAudited(action = "PRODUCT_IMPORT", detail = "'reset=' + #reset")
    public ResponseEntity<?> syncProducts(
            @RequestParam(name = "reset", defaultValue = "false") boolean reset) {
        return ProductImportSupport.launch(productImportService, reset);
    }

    @Operation(summary = "トップページの商品",
            description = "サブカテゴリーごとに最大 4 件。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductDto.class))))
    @GetMapping(value = "/product/frontpage")
    ResponseEntity<?> loadProductsinFrontPage() {

        try {
            List<ProductDto> response = productService.warmUpProductCaches(4); // 페이지 크기를 4으로 설정 [JA] ページサイズを 4 に設定

            return new ResponseEntity<>(response, HttpStatus.OK);

        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }

    }

    
    @Operation(summary = "商品一覧",
            description = "サブカテゴリーごとに最大 20 件。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductDto.class))))
    @GetMapping(value = "/product/products")
    ResponseEntity<?> getProducts() {

        try {
            List<ProductDto> response = productService.warmUpProductCaches(20); // 페이지 크기를 20으로 설정 [JA] ページサイズを 20 に設定

            return new ResponseEntity<>(response, HttpStatus.OK);

        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }

    }

    

    @Operation(summary = "カテゴリーの商品一覧(カーソル)",
            description = "category はカテゴリー名。cursorId は最後に受け取った商品 id で、最初は -1。pageSize には上限がある。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductDto.class))))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @GetMapping(value = "/product/products/page")
    ResponseEntity<?> getProducts(@RequestParam("category") String category, @RequestParam("cursorId") String cursorId, @RequestParam("pageSize") int pageSize) {

        try {
           
            // 상한 — 공개 경로라 상한이 없으면 pageSize=1000000 으로 카테고리 전체를 읽어 캐시에 넣고, 크기마다 키가 새로 생긴다.
            // [JA] 上限 — 公開経路なので上限がないと pageSize=1000000 でカテゴリ全体を読んでキャッシュに入れ、サイズごとにキーが新しくできる。
            int size = Math.max(1, Math.min(pageSize, ProductService.MAX_PUBLIC_PAGE_SIZE));
            List<ProductDto> response = productService.getProductsByCategory(category, Long.parseLong(cursorId), size);
           
            return new ResponseEntity<>(response, HttpStatus.OK);

        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }

    }

    @Operation(summary = "商品 1 件(id)")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = ProductDto.class)))
    @ApiResponse(responseCode = "400", description = "id の誤り、または存在しない商品")
    @GetMapping("/{productId}")
    ResponseEntity<?> getParentProduct(@PathVariable("productId") String productId) {

        try {

            ProductDto dto = productService.getProductById(Long.parseLong(productId));

            return new ResponseEntity<>(dto, HttpStatus.OK);
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }
   

    /** 한 요청에 담을 수 있는 id 수. 장바구니는 수십 개 단위다 — 그 이상은 잘못된 호출이다. */
    // [JA] 1 リクエストに入れられる id の数。カートは数十個単位である — それ以上は誤った呼び出しである。
    public static final int MAX_BATCH_IDS = 100;

    /**
     * 여러 상품을 한 번에 — {@code GET /api/products/info?ids=1&ids=2}.
     *
     * <p>cart-service 가 장바구니 항목마다 {@code /api/{productId}} 를 직렬로 부르던 것을
     * 대체한다. 찾지 못한 id 는 목록에서 빠질 뿐 실패가 아니다 — 부분 성공을 200 으로 돌려주고
     * 호출자가 id 로 대조한다. 빈 목록이나 상한 초과는 400 이다.
     *
     * <p>[JA] 複数の商品を一度に — {@code GET /api/products/info?ids=1&ids=2}。
     *      cart-service がカート項目ごとに {@code /api/{productId}} を直列に呼んでいたものを
     *      置き換える。見つからない id は一覧から抜けるだけで失敗ではない — 部分成功を 200 で返し、
     *      呼び出し元が id で突き合わせる。空の一覧や上限超過は 400 である。
     */
    @Operation(summary = "商品の一括取得")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductDto.class))))
    @ApiResponse(responseCode = "400", description = "ids が空、または上限を超えた")
    @GetMapping("/products/info")
    public ResponseEntity<?> getProductsInfo(@RequestParam("ids") List<Long> ids,
            // 합성 고객 여정(docs/133 §5-4) — 게이트웨이가 검증된 토큰에만 싣고, cart-service 가 손님 요청의 값을 그대로 넘긴다.
            // [JA] 合成顧客の旅 — ゲートウェイが検証済みトークンにだけ載せ、cart-service が顧客の要求の値をそのまま渡す。
            @RequestHeader(value = SyntheticJourney.USER_HEADER, required = false) String synthetic) {
        if (ids == null || ids.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("ids is empty"));
        }
        if (ids.size() > MAX_BATCH_IDS) {
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("too many ids: " + ids.size() + " > " + MAX_BATCH_IDS));
        }
        return ResponseEntity.ok(productService.getProductsByIds(ids, SyntheticJourney.isSyntheticCaller(synthetic)));
    }

    @Operation(summary = "商品詳細(slug)",
            description = "slug の代わりに商品 id も受け付ける。在庫は決済前の予約を引いた値。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = ProductDto.class)))
    @ApiResponse(responseCode = "400", description = "存在しない商品")
    @GetMapping("/product/{slug}")
    public ResponseEntity<?> getProductInfo(@PathVariable(value="slug", required = true) String slug
            ) {
        try {
            List<ProductDto> dto = productService.getProductsBySlug(slug);
            // slug 로 못 찾았고 숫자면 상품 id 로 본다 — 장바구니·체크아웃·주문 품목은 slug 를 모르고 상품 id 만 안다.
            // [JA] slug で見つからず数字なら商品 id とみなす — カート・チェックアウト・注文品目は slug を知らず商品 id だけを知る。
            if (dto.isEmpty() && slug.chars().allMatch(Character::isDigit) && !slug.isEmpty() && slug.length() < 19) {
                // 합성 상품(docs/133 §5-4)은 이 길로 열리지 않는다 — 질의로 읽어 필터가 뺀다. id 로 여는 상세는 /api/{productId}.
                // [JA] 合成商品はこの経路では開かない(クエリで読むのでフィルターが外す)。id の詳細は /api/{productId}。
                dto = productService.getProductsByIds(List.of(Long.parseLong(slug)));
            }

            return new ResponseEntity<>(stockAvailability.apply(dto.get(0)), HttpStatus.OK);
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PRODUCT_IS_EMPTY));
        }
    }

    @Operation(summary = "カートに入れる行の情報",
            description = "style は商品の SKU(色)の順番、size はサイズの順番(どちらも 0 始まり)。結果をそのまま cart-service の PUT /items に渡す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = ProductInfoDto.class)))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @ApiResponse(responseCode = "409", description = "売り切れ、または存在しない商品 · 色 · サイズ")
    @GetMapping("/cart/{product_id}")
    public ResponseEntity<?> getCartProductInfo(@PathVariable(value="product_id", required = true) String product_id,
            @RequestParam("style") int style, @RequestParam("size") int size)

    {
        try {
            ProductInfoDto dto = stockAvailability.apply(
                    productService.getCartProductInfo(Long.parseLong(product_id), style, size));
            // null(품절로 내림·없는 상품·없는 스타일)은 409 — 200 빈 본문이면 화면은 수량이 없으니 "모자라지 않다" 로
            //    읽고 그대로 장바구니에 담는다.
            // [JA] null(品切れで下げた・ない商品・ないスタイル)は 409 — 200 の空本文だと画面は数量がないので「足りている」と読み、そのままカートに入れる。
            if (dto == null) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(new MessageResponse(StatusMessages.PRODUCT_NOT_AVAILABLE));
            }

            return new ResponseEntity<>(dto, HttpStatus.OK);
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PRODUCT_IS_EMPTY));
        }

    }

    /**
     * 장바구니 항목 여러 개의 (상품, 스타일, 사이즈) 정보를 한 번에 —
     * {@code GET /api/cart/info?items=1:0:0&items=2:1:0}.
     *
     * <p>{@code GET /api/cart/{productId}?style=&size=} 를 항목마다 부르던 것의 대체다.
     * GET 인 이유는 {@code CartProductInfoRequest} 참조 — 서비스 간 호출에는 {@code User-Id} 가
     * 없어 POST 는 {@code AdminWriteInterceptor} 에 막힌다. 응답은 {@code Map<key, ProductInfoDto>}
     * 이고 못 찾은 항목은 맵에서 빠질 뿐 200 이다. 빈 목록·상한 초과·형식 오류는 400.
     *
     * <p>[JA] カート項目複数の(商品, スタイル, サイズ)情報を一度に —
     *      {@code GET /api/cart/info?items=1:0:0&items=2:1:0}。
     *      {@code GET /api/cart/{productId}?style=&size=} を項目ごとに呼んでいたものの代替である。
     *      GET である理由は {@code CartProductInfoRequest} 参照 — サービス間呼び出しには {@code User-Id} が
     *      ないので POST は {@code AdminWriteInterceptor} に阻まれる。応答は {@code Map<key, ProductInfoDto>}
     *      で、見つからない項目はマップから抜けるだけで 200 である。空の一覧・上限超過・形式エラーは 400。
     */
    @Operation(summary = "カートに入れる行の情報(一括)",
            description = "items は「商品 id:style:size」(例 1:0:0)。応答のキーは要求した items の値で、見つからない項目は入らない。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", additionalPropertiesSchema = ProductInfoDto.class)))
    @ApiResponse(responseCode = "400", description = "items が空、形式の誤り、または上限を超えた")
    @GetMapping("/cart/info")
    public ResponseEntity<?> getCartProductsInfo(@RequestParam("items") List<String> items,
            // 합성 손님은 합성 상품만 · 진짜 손님은 진짜 상품만 담는다(docs/133 §5-4). [JA] 合成顧客は合成商品だけ、本物の顧客は本物の商品だけ。
            @RequestHeader(value = SyntheticJourney.USER_HEADER, required = false) String synthetic) {
        if (items == null || items.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("items is empty"));
        }
        if (items.size() > MAX_BATCH_IDS) {
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("too many items: " + items.size() + " > " + MAX_BATCH_IDS));
        }
        List<CartProductInfoRequest.Item> parsed = new ArrayList<>(items.size());
        try {
            for (String key : items) {
                parsed.add(CartProductInfoRequest.Item.parse(key));
            }
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
        // 트랜잭션(getCartProductsInfo) 이 끝난 뒤에 뺀다 — StockAvailability 참조.
        // [JA] トランザクション(getCartProductsInfo)が終わった後に引く — StockAvailability 参照。
        return ResponseEntity.ok(stockAvailability.apply(productService.getCartProductsInfo(parsed, SyntheticJourney.isSyntheticCaller(synthetic))));
    }

    /**
     * 장바구니 항목들의 지금 재고 — {@code GET /api/stock?items=1:5:M&items=2:6:270}(상품id:색상id:사이즈).
     *
     * <p>장바구니 화면은 담을 때 받은 수량을 들고 있다 — 며칠 전 값일 수 있다. 화면에 들어올 때·돌아올 때 이것으로 새로 본다.
     * 응답은 {@code {키: {quantity, onHold, status}}} 이고 {@code quantity} 는 다른 주문의 결제 전 예약을 뺀 값이다(docs/59 §5).
     * 없는 옵션은 맵에서 빠진다. 형식 오류·상한 초과는 400, 재고를 읽지 못하면 <b>503</b> — 빈 맵(=모두 없음)과 구분돼야
     * 화면이 가진 값을 지우지 않는다.
     *
     * <p>[JA] カート項目の今の在庫 — {@code GET /api/stock?items=1:5:M&items=2:6:270}(商品id:色id:サイズ)。
     *      カート画面は追加時に受け取った数量を持っている — 数日前の値かもしれない。画面に入るとき・戻るときにこれで見直す。
     *      応答は {@code {キー: {quantity, onHold, status}}} で、{@code quantity} は他の注文の決済前予約を引いた値である(docs/59 §5)。
     *      存在しないオプションはマップから抜ける。形式エラー・上限超過は 400、在庫を読めなければ <b>503</b> — 空のマップ(=すべてなし)と区別されてこそ
     *      画面が持っている値を消さない。
     */
    @Operation(summary = "在庫の一括照会",
            description = "応答のキーは要求した items の値。onHold は他の人が決済中に押さえている数。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", additionalPropertiesSchema = com.project.catalog_service.service.StockAvailability.OptionStock.class)))
    @ApiResponse(responseCode = "400", description = "items が空、形式の誤り、または上限を超えた")
    @ApiResponse(responseCode = "503", description = "一時的に照会できない")
    @GetMapping("/stock")
    public ResponseEntity<?> getStock(@RequestParam("items") List<String> items) {
        if (items == null || items.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("items is empty"));
        }
        if (items.size() > MAX_BATCH_IDS) {
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("too many items: " + items.size() + " > " + MAX_BATCH_IDS));
        }
        try {
            return ResponseEntity.ok(stockAvailability.optionStock(items));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            log.warn("장바구니 재고 조회 실패 ({})", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("재고를 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요."));
        }
    }

    /**
     * 색상 여러 개를 한 번에 — {@code GET /api/colors/info?ids=1&ids=2}. 주문 상품·장바구니
     * 항목마다 {@code /api/color/{id}} 를 부르던 것의 대체다. 못 찾은 id 는 빠질 뿐 200.
     *
     * <p>[JA] 色の複数件を一度に — {@code GET /api/colors/info?ids=1&ids=2}。注文商品・カート
     *      項目ごとに {@code /api/color/{id}} を呼んでいたものの代替である。見つからない id は抜けるだけで 200。
     */
    @Operation(summary = "商品カラーの一括取得")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductColorDto.class))))
    @ApiResponse(responseCode = "400", description = "ids が空、または上限を超えた")
    @GetMapping("/colors/info")
    public ResponseEntity<?> getColorsInfo(@RequestParam("ids") List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("ids is empty"));
        }
        if (ids.size() > MAX_BATCH_IDS) {
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("too many ids: " + ids.size() + " > " + MAX_BATCH_IDS));
        }
        return ResponseEntity.ok(productService.getColorsByIds(ids));
    }

    @Operation(summary = "商品カラー 1 件")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = ProductColorDto.class)))
    @ApiResponse(responseCode = "400", description = "存在しない色")
    @GetMapping("/color/{colorId}")
    public ResponseEntity<?> getColorInfo(@PathVariable("colorId") String colorId) {

        log.info("Feign :" + colorId);

        try {
            ProductColorDto dto = productService.getColorAttributeInfo(Long.parseLong(colorId));

            return new ResponseEntity<>(dto, HttpStatus.OK);
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.COLOR_ATTRIBUTE_NOT_FOUND));
        }

    }

     @PostMapping("/product")
     @AdminAudited(action = "PRODUCT_CREATE", target = "#request?.name", detail = "#request?.sku")
    public ResponseEntity<?> addProduct(
            @RequestPart("product") ProductRequest request,
            @RequestParam(value = "images", required = false) List<MultipartFile> images,
            @RequestParam(value = "colorImage", required = false) MultipartFile colorImage) {

        try {

            ProductSku skuProject = productService.addProduct(request, images, colorImage);
            // 엔티티를 그대로 직렬화하지 않는다 — 지연 프록시가 터질 수 있고, 화면의
            // 다음 단계(색상 변형 이어서 등록)에 필요한 productId 는 @JsonBackReference
            // 에 잘린다. 필요한 값만 명시적으로 준다.
            // [JA] エンティティをそのまま直列化しない — 遅延プロキシが壊れうるし、画面の次の段階(色バリエーション続けて登録)に必要な productId は
            //     @JsonBackReference で切られる。必要な値だけを明示的に渡す。
            Product owner = skuProject.getProduct();
            return new ResponseEntity<>(new com.project.common.dto.catalog.response.ProductCreatedResponse(
                    skuProject.getSku(),
                    owner != null ? owner.getProductId() : null,
                    owner != null ? owner.getSlug() : null), HttpStatus.OK);

        } catch (IllegalArgumentException e) {
            // 잘못된 입력(없는 카테고리·숫자 아닌 배송비·이미지 누락…)은 전부 이 예외로
            // 온다 — 400 으로 알린다(200 + 빈 본문이면 화면은 "등록 완료"를 띄우는데
            // 실제로는 아무것도 안 만들어진다).
            // [JA] 不正な入力(ないカテゴリ・数字でない送料・画像欠落…)はすべてこの例外で来る — 400 で知らせる(200 + 空本文だと画面は「登録完了」を出すが実際は何も作られない)。
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));

        }

    }
    

    // ── 수정·상태·삭제 — 전부 쓰기 메서드라 AdminWriteInterceptor 가 관리자만 통과시킨다 ──
    // [JA] ── 修正・状態・削除 — すべて書き込みメソッドなので AdminWriteInterceptor が管理者だけを通す ──

    @org.springframework.web.bind.annotation.PutMapping("/product/{productId}")
    @AdminAudited(action = "PRODUCT_UPDATE", target = "#productId", detail = "#request?.name")
    public ResponseEntity<?> updateProduct(
            @org.springframework.web.bind.annotation.PathVariable Long productId,
            @org.springframework.web.bind.annotation.RequestBody com.project.common.dto.catalog.request.ProductEditRequest request) {
        try {
            return ResponseEntity.ok(productService.updateProduct(productId, request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /** 품절(SOLD_OUT)·복귀(ACTIVE). DELETED 도 받지만 아래 DELETE 가 의도를 더 잘 드러낸다. */
    // [JA] 品切れ(SOLD_OUT)・復帰(ACTIVE)。DELETED も受け付けるが、下の DELETE のほうが意図をよく表す。
    @org.springframework.web.bind.annotation.PatchMapping("/product/{productId}/status")
    @AdminAudited(action = "PRODUCT_STATUS", target = "#productId", detail = "#status")
    public ResponseEntity<?> updateProductStatus(
            @org.springframework.web.bind.annotation.PathVariable Long productId,
            @org.springframework.web.bind.annotation.RequestParam String status) {
        try {
            return ResponseEntity.ok(productService.updateStatus(productId, status));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 합성 상품 표지(docs/133 §5-4) — 단 상품은 목록 · 검색에서 빠지고 합성 고객 여정만 살 수 있다. 팔린 적이 있는 상품에는 달 수 없다.
     * [JA] 合成商品の印 — 付けた商品は一覧 · 検索から外れ、合成顧客の旅だけが買える。
     */
    @org.springframework.web.bind.annotation.PatchMapping("/product/{productId}/synthetic")
    @AdminAudited(action = "PRODUCT_SYNTHETIC", target = "#productId", detail = "'synthetic=' + #value")
    public ResponseEntity<?> markSynthetic(
            @org.springframework.web.bind.annotation.PathVariable Long productId,
            @org.springframework.web.bind.annotation.RequestParam boolean value) {
        try {
            return ResponseEntity.ok(productService.markSynthetic(productId, value));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /** 합성 상품의 재고를 손으로 채운다 — 매일은 {@code SyntheticRestockJob} 이 한다. 진짜 상품은 건드리지 않는다. [JA] 合成商品の在庫を手動で補充する — 毎日は SyntheticRestockJob が行う。本物の商品には触れない。 */
    @PostMapping("/product/synthetic/restock")
    @AdminAudited(action = "PRODUCT_SYNTHETIC_RESTOCK", detail = "'quantity=' + #quantity")
    public ResponseEntity<?> restockSynthetic(@org.springframework.web.bind.annotation.RequestParam int quantity) {
        try {
            return ResponseEntity.ok(java.util.Map.of("rows", productService.restockSynthetic(quantity)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 소프트 삭제. 행은 남지만(SKU·주문 이력·리뷰가 참조한다) 모든 조회에서 사라진다.
     * ⚠️ 애플리케이션에서는 되돌릴 수 없다 — V8 마이그레이션 주석의 SQL 로만 복구된다.
     *
     * <p>[JA] ソフト削除。行は残るが(SKU・注文履歴・レビューが参照する)すべての照会から消える。
     *      ⚠️ アプリケーションでは戻せない — V8 マイグレーションのコメントの SQL でのみ復旧できる。
     */
    @org.springframework.web.bind.annotation.DeleteMapping("/product/{productId}")
    @AdminAudited(action = "PRODUCT_DELETE", target = "#productId")
    public ResponseEntity<?> deleteProduct(@org.springframework.web.bind.annotation.PathVariable Long productId) {
        try {
            productService.updateStatus(productId, "DELETED");
            return ResponseEntity.ok(new MessageResponse("deleted"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    // Create Products
    @PostMapping("/products")
    @AdminAudited(action = "PRODUCT_CREATE_MANY", detail = "'count=' + #products?.size()")
    public ResponseEntity<?> addProducts(@RequestPart("products") List<ProductAddRequest> products, @RequestPart("image")
    List<MultipartFile> images, @RequestPart("colorImage") List<MultipartFile> colorImages
    ) {

        
        try {
            List<ProductSku> response = productService.load(products, images, colorImages);

            return new ResponseEntity<>(response, HttpStatus.OK);

        } catch (IOException | IllegalArgumentException e) {
            // IllegalArgumentException — 상품 수보다 파일이 적다(올리기 전에 거절). [JA] 商品数よりファイルが少ない(上げる前に拒否)。
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));

        }
    }


    /**
     * 별점 — 내부 전용(AdminWriteInterceptor). user-service 가 리뷰 평균을 보낸다. 범위를 벗어나거나 NaN 이면 거절한다 —
     * 빈 목록의 평균은 NaN 이다(ReviewService.publishRating 주석).
     * <p>[JA] 評点 — 内部専用(AdminWriteInterceptor)。user-service がレビュー平均を送る。範囲外や NaN は拒否する — 空リストの平均は NaN(ReviewService.publishRating のコメント)。
     */
    /**
     * 별점 묶음 — 내부 전용({@code /api/internal/} 은 AdminWriteInterceptor · 경로 규칙 INTERNAL_AUTH_PATH_RULES). user-service 의 매일
     * 재조정이 500 개씩 보낸다(docs/122 R4). 바뀐 행만 쓴다. 범위 밖 · NaN 은 그 항목만 거절하고 수를 돌려준다.
     */
    // [JA] 評点の一括 — 内部専用。user-service の毎日の再調整が 500 件ずつ送る。変わった行だけを書く。
    @PostMapping("/internal/product/ratings")
    public ResponseEntity<?> updateRatings(@RequestBody List<RatingBatchService.RatingUpdate> updates) {
        if (updates == null || updates.size() > RatingBatchService.MAX_BATCH) {
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("별점은 한 번에 " + RatingBatchService.MAX_BATCH + " 개까지 받습니다."));
        }
        return ResponseEntity.ok(ratingBatchService.apply(updates));
    }

    @PutMapping("/product/rating")
    public ResponseEntity<?> updateRating(@RequestParam("id") Long id, @RequestParam("rating") float rating) {
        if (!Float.isFinite(rating) || rating < 0f || rating > 5f) {
            return ResponseEntity.badRequest().body(new MessageResponse("별점은 0 이상 5 이하여야 합니다."));
        }
        productService.updateRating(id, rating);
        return ResponseEntity.ok().build();
    }
    
}
