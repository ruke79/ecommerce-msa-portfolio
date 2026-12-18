package com.project.userservice.service;

import java.util.Optional;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import com.project.common.constants.OperationStatus;
import com.project.common.dto.ProductDto;
import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.model.User;
import com.project.userservice.model.WishItem;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.repository.jpa.WishiItemRepository;
import com.project.userservice.security.request.WishListRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class WishItemService {

    private final UserRepository userRepository;
    private final WishiItemRepository wishItemRepository;
    private final CatalogServiceClient catalogServiceClient;

    public OperationStatus addWishList(String username, WishListRequest request) {

        Long id = Long.parseLong(request.getId());

        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("User not found"));

        if (null != user) {

            ResponseEntity<ProductDto> product = catalogServiceClient.getProductInfo(request.getId());

            if (null != product) {

                Optional<WishItem> existed = user.getWishLists().stream()
                        // equals 로 비교한다 — 박싱된 Long 끼리 `==` 는 참조 비교라 -128~127 밖에서 중복을 못 잡는다.
                        // style 이 NULL 인 옛 행이 있을 수 있어 Objects.equals.
                        // [JA] equals で比較する — ボックス化された Long 同士の `==` は参照比較なので -128~127 の外で重複を捕まえられない。
                        //      style が NULL の古い行があり得るので Objects.equals。
                        .filter(x -> id.equals(x.getProductId()) && java.util.Objects.equals(x.getStyle(), request.getStyle()))
                        .findFirst();

                if (existed.isPresent()) {

                    return OperationStatus.OS_ALREADY_EXISTED;

                } else {

                    WishItem wish = new WishItem(request.getStyle(), id);
                    
                    user.getWishLists().add(wish);

                    wish.setUser(user);

                    try {
                        wishItemRepository.saveAndFlush(wish);
                    } catch (org.springframework.dao.DataIntegrityViolationException e) {
                        // 동시에 온 두 번째 요청 — 위의 확인은 둘 다 "없음" 을 읽는다. DB 의 유니크(V18)가 막은 것이니 "이미 있음" 이다.
                        // [JA] 同時に来た二つ目のリクエスト — DB のユニーク(V18)が防いだので「既にある」。
                        return OperationStatus.OS_ALREADY_EXISTED;
                    }

                    return OperationStatus.OS_SUCCESS;
                }

            }
        }

        return OperationStatus.OS_FAILED;
    }

}
