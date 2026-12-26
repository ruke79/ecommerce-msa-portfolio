package com.project.cart_service.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.project.common.exception.ClientMessage;

import java.util.List;


import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;


import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.project.common.dto.CartDto;
import com.project.common.dto.ProductInfoDto;
import com.project.common.dto.cart.request.CartRequest;

import com.project.common.dto.cart.response.CartResponse;
import com.project.common.dto.catalog.request.ProductInfoRequest;
import com.project.common.response.MessageResponse;
import com.project.cart_service.model.Cart;


import com.project.cart_service.service.CartService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("api/cart/")
@RequiredArgsConstructor
public class CartController {

    private final CartService cartService;

    /**
     * 실패 응답 — 고칠 수 있는 요청({@code IllegalArgumentException}: 수량 범위 · catalog 가 모르는 상품 · 색상 · 사이즈)만 400,
     * 나머지(DB 커넥션 대기 시간 초과 · catalog 호출 실패 …)는 503. 원인은 로그에 남긴다.
     * 서버 쪽 실패를 400 으로 내지 않는다 — 4xx 는 "다시 해도 소용없다" 는 뜻이고, 5xx 를 보는 경보 · 오류율에서도 빠진다.
     *
     * <p>[JA] 失敗の応答 — 直せる要求(IllegalArgumentException)だけ 400、それ以外(DB 接続待ちのタイムアウト · catalog 呼び出しの失敗)は 503。
     * サーバー側の失敗を 400 にしない — 4xx は「やり直しても無駄」の意味で、5xx を見る警報 · エラー率からも漏れる。
     */
    static ResponseEntity<MessageResponse> failure(String what, Long userId, RuntimeException e) {
        if (e instanceof IllegalArgumentException) {
            log.info("장바구니 {} 거절 userId={} — {}", what, userId, e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
        log.warn("장바구니 {} 실패 userId={}", what, userId, e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(new MessageResponse(ClientMessage.of(e)));
    }

    
    


    /**
     * 🔒 장바구니 저장. 신원은 게이트웨이가 검증한 토큰의 uid({@code User-Id} 헤더) 하나다 — 본문의 email 은 읽지 않는다
     * (본문을 믿으면 남의 장바구니를 덮어쓸 수 있다, docs/38 §1.6).
     * [JA] カートの保存。身元はゲートウェイが検証したトークンの uid({@code User-Id} ヘッダ)だけ — 本文の email は読まない(本文を信じると他人のカートを上書きできる)。
     */
    @Operation(summary = "カート全体を保存",
            description = "本人のカートを本文の内容で置き換える。金額はサーバーが決める。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = CartResponse.class)))
    @ApiResponse(responseCode = "400", description = "数量の範囲外、または存在しない商品 · 色 · サイズ")
    @ApiResponse(responseCode = "503", description = "商品の照会に失敗した(やり直せる)")
    @PostMapping("/savecart")
    ResponseEntity<?> saveCart(@Valid @RequestBody CartRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

                 if (userId == null) {
                     return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                             .body(new MessageResponse("로그인이 필요합니다."));
                 }

                 Cart cart;
                 try {
                     cart = cartService.saveCart(request, userId);
                 } catch (RuntimeException e) {
                     // 수량이 범위 밖(IllegalArgumentException)은 400, catalog 호출 실패 · 서킷 브레이커 열림 · DB 는 503 — 다른 장바구니 경로와 같다.
                     // [JA] 範囲外の数量は 400、catalog の失敗 · ブレーカー開 · DB は 503 — 他のカート経路と同じ。
                     return failure("저장", userId, e);
                 }

                 if (null != cart ) {

                    CartResponse response = new CartResponse(Long.toString(cart.getCartId()), cart.getCartTotal());

                    return new ResponseEntity<>(response, HttpStatus.OK);
                }
                else {
                    return ResponseEntity.status(HttpStatus.OK).build();
                }

            
    }
    /**
     * 🔒 장바구니 읽기. 신원은 게이트웨이가 검증한 토큰에서만 온다 — {@code User-Id}(토큰의 uid),
     * 클라이언트가 보낸 동명 헤더는 게이트웨이가 지운다. 쿼리 파라미터는 무시한다.
     *
     * <p>장바구니는 id 로 저장되므로 user-service 에 묻지 않고 토큰의 id 를 그대로 쓴다(docs/48 §6-①, order 와 같다).
     * [JA] カートの読み取り。身元はゲートウェイが検証したトークンからだけ — 同名のクライアントヘッダはゲートウェイが消す。クエリパラメータは無視する。
     */
    @Operation(summary = "カートを読む")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductInfoDto.class))))
    @ApiResponse(responseCode = "503", description = "一時的に読めない — 空のカートとは区別する")
    @GetMapping("/loadcart")
    ResponseEntity<?> loadCart(@RequestHeader(value = "User-Id", required = false) Long userId) {

            if (userId == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(new MessageResponse("로그인이 필요합니다."));
            }

            try {
                List<ProductInfoDto> response = cartService.loadCart(userId);

                return new ResponseEntity<>(response, HttpStatus.OK);
            } 
            catch(RuntimeException e) {
                // 읽기 실패는 503 — 200 + 빈 본문이면 "장바구니 없음" 과 구별되지 않아 화면이 장바구니를 비운다.
                // 실패는 실패로 알리고(화면은 가진 것을 그대로 둔다) 원인을 남긴다.
                // [JA] 読み取り失敗は 503 — 200 + 空の本文だと「カートなし」と区別できず画面がカートを空にする。失敗は失敗として知らせ、原因を残す。
                log.warn("장바구니 읽기 실패 userId={}", userId, e);
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(new MessageResponse(ClientMessage.of(e)));
            }
        
    }

    // ── 서버가 장바구니의 기준 — 담기·수량·삭제 (docs/40 0-b 2단계) ─────────────────────────────
    // 서버가 장바구니의 기준이라 다른 기기에서도 같은 장바구니가 보인다.
    // 응답은 언제나 지금 장바구니 전체(loadcart 와 같은 모양) — 화면은 그것을 그대로 쓴다.
    // [JA] サーバーがカートの基準 — 追加 · 数量 · 削除。別の端末でも同じカートが見える。応答はいつも今のカート全体で、画面はそれをそのまま使う。

    /** 담기 — 같은 줄(상품·색상·사이즈)이면 수량을 이 값으로. 본문은 catalog 의 담기 응답 + qty·_uid 다. */
    // [JA] 追加 — 同じ行(商品・色・サイズ)なら数量をこの値に。本文は catalog の追加応答 + qty・_uid である。
    @Operation(summary = "カートに入れる",
            description = "同じ行(商品 · 色 · サイズ)があれば数量をこの値にする。応答は変更後のカート全体。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductInfoDto.class))))
    @ApiResponse(responseCode = "400", description = "数量の範囲外、または存在しない商品 · 色 · サイズ")
    @ApiResponse(responseCode = "503", description = "一時的な失敗")
    @PutMapping("/items")
    ResponseEntity<?> putItem(@RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestBody ProductInfoDto item) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        try {
            return ResponseEntity.ok(cartService.putItem(userId, item));
        } catch (RuntimeException e) {
            return failure("putItem", userId, e);
        }
    }

    /** 수량 — 0 이하면 뺀다. */
    // [JA] 数量 — 0 以下なら外す。
    @Operation(summary = "数量を変える",
            description = "0 以下なら行を削除する。応答は変更後のカート全体。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductInfoDto.class))))
    @ApiResponse(responseCode = "400", description = "数量の範囲外")
    @ApiResponse(responseCode = "503", description = "一時的な失敗")
    @org.springframework.web.bind.annotation.PatchMapping("/items")
    ResponseEntity<?> setItemQty(@RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestParam("productId") Long productId, @RequestParam("colorId") Long colorId,
            @RequestParam(value = "size", required = false, defaultValue = "") String size,
            @RequestParam("qty") int qty) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        try {
            return ResponseEntity.ok(cartService.setItemQty(userId, productId, colorId, size, qty));
        } catch (RuntimeException e) {
            return failure("setItemQty", userId, e);
        }
    }

    /** 빼기. */
    // [JA] 外す。
    @Operation(summary = "カートから削除",
            description = "応答は変更後のカート全体。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductInfoDto.class))))
    @ApiResponse(responseCode = "503", description = "一時的な失敗")
    @org.springframework.web.bind.annotation.DeleteMapping("/items")
    ResponseEntity<?> removeItem(@RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestParam("productId") Long productId, @RequestParam("colorId") Long colorId,
            @RequestParam(value = "size", required = false, defaultValue = "") String size) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        try {
            return ResponseEntity.ok(cartService.removeItem(userId, productId, colorId, size));
        } catch (RuntimeException e) {
            return failure("removeItem", userId, e);
        }
    }

    @Operation(summary = "行の価格 · 在庫を今の値に更新",
            description = "送った行を今の価格 · 在庫で計算し直して返す(保存はしない)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProductInfoDto.class))))
    @ApiResponse(responseCode = "400", description = "行数の上限を超えた、または入力の誤り")
    @ApiResponse(responseCode = "503", description = "一時的な失敗")
    @PutMapping("/updatecart")
    // @Valid — 줄 수 상한(ProductInfoRequest.MAX_LINES). 로그인 없이 불리는 경로라 특히. [JA] 行数の上限 — ログインなしで呼ばれる経路なので特に。
    ResponseEntity<?> updateCart(@jakarta.validation.Valid @RequestBody ProductInfoRequest products) {
        

        try {
            List<ProductInfoDto> result = cartService.updateCart(products);

            return new ResponseEntity<>(result, HttpStatus.OK);
        } catch (RuntimeException e) {
            return failure("updateCart", null, e);
        }

    }

    /**
     * 🔒 loadCart 와 같은 이유로 쿼리 파라미터 대신 검증된 헤더를 쓴다. order·coupon 이 서비스 간 호출로도 부른다 —
     * 그때도 {@code User-Id} 헤더에 그 사용자의 id 를 싣는다(각자의 CartServiceClient).
     *
     * <p>[JA] 🔒 loadCart と同じ理由でクエリパラメータの代わりに検証済みヘッダを使う。order・coupon がサービス間呼び出しでも呼ぶ —
     *      そのときも {@code User-Id} ヘッダにそのユーザーの id を載せる(それぞれの CartServiceClient)。
     */
    @Operation(summary = "注文画面のカート",
            description = "選んだ行だけを、今の価格で返す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = CartDto.class)))
    @ApiResponse(responseCode = "503", description = "一時的な失敗")
    @GetMapping("/checkout")
    ResponseEntity<?> getCart(@RequestHeader(value = "User-Id", required = false) Long userId) {

            if (userId == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(new MessageResponse("로그인이 필요합니다."));
            }

            try {
                // 주문의 근거 — 고른 줄의 가격을 catalog 의 지금 값으로 맞춰 돌려준다(CartService.getCartForCheckout)
                // [JA] 注文の根拠 — 選んだ行の価格を catalog の今の値に合わせて返す(CartService.getCartForCheckout)
                CartDto response = cartService.getCartForCheckout(userId);

                return new ResponseEntity<>(response, HttpStatus.OK);
            } catch (RuntimeException e) {
                return failure("checkout", userId, e);
            }

    }
        
    /**
     * 장바구니 줄의 상품 id(order-service 가 옛 줄의 빈 상품 id 를 채울 때 부른다).
     *
     * <p>줄에 상품 id 가 없으면(옛 스키마의 줄) 404 다.
     * [JA] カート行の商品 id(order-service が古い行の空の商品 id を埋めるときに呼ぶ)。
     */
    @Operation(summary = "カート行の商品 id")
    @ApiResponse(responseCode = "200", description = "OK")
    @ApiResponse(responseCode = "404", description = "行がない、または商品 id を持たない古い行", content = @Content)
    @GetMapping("/{cartProductId}") 
    ResponseEntity<String> getProductId(@PathVariable("cartProductId") String cartProdcutId) {
          Long productId;
          try {
              productId = cartService.getProductId(cartProdcutId);
          } catch (RuntimeException e) {
              return ResponseEntity.notFound().build();
          }
          return productId == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(Long.toString(productId));
    }

}
