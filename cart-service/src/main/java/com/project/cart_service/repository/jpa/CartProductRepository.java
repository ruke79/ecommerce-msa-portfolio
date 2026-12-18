package com.project.cart_service.repository.jpa;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.project.cart_service.model.CartProduct;

@Repository
public interface CartProductRepository extends JpaRepository<CartProduct, Long> {
}