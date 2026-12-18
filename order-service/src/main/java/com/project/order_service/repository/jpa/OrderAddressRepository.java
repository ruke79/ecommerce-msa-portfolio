package com.project.order_service.repository.jpa;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.project.order_service.model.OrderAddress;


@Repository
public interface OrderAddressRepository extends JpaRepository<OrderAddress, Long> {

    // 주문 id 로 주소를 찾는 조회는 없다 — 주소는 주문이 가리킨다(Order.getShippingAddress, V25).
    // [JA] 注文 id で住所を探す照会はない — 住所は注文が指す(Order.getShippingAddress, V25)。

    @Override
    Optional<OrderAddress> findById(Long id);
}