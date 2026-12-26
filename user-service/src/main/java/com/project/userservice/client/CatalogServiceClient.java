package com.project.userservice.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;

import com.project.common.dto.ProductDto;






/**
 * 마이크로서비스 간의 호출을 위한 feignclient
 *
 * <p>[JA] マイクロサービス間の呼び出しのための FeignClient
 */
@FeignClient(name="catalog-service", url="${feign.catalog-url}", primary = false, qualifiers = "rawCatalogServiceClient")
public interface CatalogServiceClient {

   @RequestMapping(method=RequestMethod.PUT, value="/api/product/rating")
   public void updateRating(@RequestParam("id") Long id, @RequestParam("rating") float rating);

   /**
    * 별점 묶음(docs/122 R4) — 매일 재조정이 500 개씩 보낸다. catalog 는 값이 바뀐 행만 쓴다. 내부 경로라 경로 규칙
    * (INTERNAL_AUTH_PATH_RULES)에 user-service 로 올라 있다.
    */
   // [JA] 評点の一括 — 毎日の再調整が 500 件ずつ送る。catalog は値が変わった行だけを書く。
   @RequestMapping(method=RequestMethod.POST, value="/api/internal/product/ratings")
   public RatingBatchResult updateRatings(@org.springframework.web.bind.annotation.RequestBody java.util.List<RatingUpdate> updates);

   record RatingUpdate(Long id, float rating) {
   }

   record RatingBatchResult(int received, int changed, int rejected) {
   }

   @RequestMapping(method=RequestMethod.GET, value="/api/{productId}")
   public ResponseEntity<ProductDto> getProductInfo(@PathVariable("productId") String productId);
}
