package com.project.userservice.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonBackReference;

import io.hypersistence.utils.hibernate.id.Tsid;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;


/**
 * 인자 없는 생성자가 있어야 한다({@code @SuperBuilder} 만으로는 없다). JPA 는 DB 에서 읽은 행으로 엔티티를 만들 때 그 생성자를
 * 쓴다 — 없으면 쓰기는 되고 <b>읽기</b>가 전부 실패한다(B-69).
 *
 * <p>[JA] 引数なしコンストラクタが必要({@code @SuperBuilder} だけではできない)。JPA は DB から読んだ行でエンティティを作るときに
 * それを使う — ないと書き込みはできても<b>読み込み</b>がすべて失敗する(B-69)。
 */
@Setter
@Entity
@Getter
@SuperBuilder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
// 인덱스는 Flyway 가 소유한다 — review 본문 같은 긴 열에는 인덱스를 두지 않는다(B-tree 한도, V16).
// [JA] インデックスは Flyway が所有する — review 本文のような長い列にはインデックスを置かない(B-tree の上限, V16)。
@Table(name="review", schema="users",
         indexes = {
          @Index(columnList = "product_id", name = "idx_review_product") }
)
public class Review extends BaseEntity{
    
    @Id @Tsid
    @Column(name = "review_id")
    private Long reviewId;

    @Builder.Default
    private float rating = 0F;

    /** 화면·서버 검증(ReviewService.validate)이 2,000자까지 받는다(V14). */
    // [JA] 画面 · サーバーの検証(ReviewService.validate)が 2,000 字まで受ける(V14)。
    @Column(length = 2000)
    private String review;

    private String size;

    private String fit;

    private List<String> images;
    
    @OneToOne(fetch=FetchType.LAZY, cascade=CascadeType.PERSIST, targetEntity=ReviewStyle.class)
    @JoinColumn(name="rstyle_id", referencedColumnName = "rstyle_id", nullable = false)
    private ReviewStyle style;

    
    @ManyToOne(fetch=FetchType.LAZY)
    @JoinColumn(name="user_id", referencedColumnName = "user_id", nullable = false)    
    @JsonBackReference
    private User reviewedBy;    
    

    private Long productId;
    

}
