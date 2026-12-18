package com.project.catalog_service.repository.jpa.data;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import com.project.catalog_service.model.ProductQA;

import java.util.Optional;

@Repository
public interface ProductQARepository extends JpaRepository<ProductQA, Long> {

    Optional<ProductQA> findById(Long id);

    Optional<ProductQA> findByQuestion(String question);
}