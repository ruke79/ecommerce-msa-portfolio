
package com.project.userservice.model;


import com.fasterxml.jackson.annotation.JsonBackReference;
import com.project.userservice.dto.AddressDto;

import io.hypersistence.utils.hibernate.id.Tsid;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Getter
@Setter
@Entity
@SuperBuilder
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED) 
/*
 * 인덱스는 Flyway 가 소유한다(V7). 여기에 @Index 를 적지 않는 이유:
 *
 *   · 조회는 전부 user_id 또는 pk 로 한다 — 이름 · 주소 열에 인덱스를 두지 않는다. 그런 인덱스는 쓰기마다
 *     갱신되고, 실명 + 전체 주소를 정렬된 형태로 한 벌 더 복제해 DB 덤프가 유출되면 "이 사람 주소 찾기" 가
 *     인덱스 스캔 한 번이 된다.
 *
 *   · 그리고 진짜 필요한 것(사용자당 기본 배송지 하나를 강제하는 **부분** 유니크 인덱스)은
 *     JPA 애너테이션으로 표현할 수 없다. 인덱스 정의가 두 곳으로 갈리느니 한 곳에 둔다.
 *
 * Hibernate 의 ddl-auto: validate 는 인덱스를 보지 않으므로 이 차이는 기동을 막지 않는다.
 *
 * <p>[JA] インデックスは Flyway が所有する(V7)。ここに @Index を書かない理由:
 * 以前は `@Index(columnList = "firstname, lastname, address1, city, state, zipCode")` があった。6 カラムの複合
 * インデックスだが、このインデックスを使うクエリが一つもなかった — 照会はすべて user_id か pk で行う。やっていたのは
 * 書き込みのたびにインデックスを更新し、実名 + 住所全体をソート済みの形でもう一組複製しておくことだけだった。
 * DB ダンプが漏れると「この人の住所探し」がインデックススキャン 1 回になる。
 * そして本当に必要なもの(ユーザーあたり既定の配送先を一つに強制する部分ユニークインデックス)は JPA アノテーションで
 * 表現できない。インデックス定義が二か所に分かれるくらいなら一か所に置く。
 * Hibernate の ddl-auto: validate はインデックスを見ないので、この差は起動を妨げない。
 */
@Table(name="shipping_address", schema="users")
public class ShippingAddress extends BaseEntity {

    
     @Id @Tsid    
    @Column(name = "shipping_address_id")
    private Long shippingAddressId;


    private String firstname;

    private String lastname;

    @NotBlank(message="주소는 공백이 없어야 합니다.")
    @Size(min=2, message="주소1은 적어도 2자 이상이어야 합니다.")
    private String address1;

    private String address2;

    @NotBlank(message="도시명은 공백이 없어야 합니다.")
    @Size(min=2, message="도시명은 적어도 2자 이상이어야 합니다.")
    private String city;

    @NotBlank(message="도명은 공백이 없어야 합니다.")
    @Size(min=2, message="도명 적어도 2자 이상이어야 합니다.")
    private String state;

    @NotBlank(message="우편번호는 공백이 없어야 합니다.")
    @Size(min=2, message="우편번호는 적어도 2자 이상이어야 합니다.")
    private String zipCode;
    
    private String country;

    private String phoneNumber;

    @ManyToOne(fetch=FetchType.LAZY)
    @JoinColumn(name="user_id", referencedColumnName = "user_id", nullable=false)
    @JsonBackReference
    private User user;    

    @Builder.Default
    private boolean active = false;
    
    /**
     * DTO 로부터 새 배송지를 만든다 — <b>매핑이 있는 유일한 자리</b>다.
     *
     * <p>매핑을 <b>여기 하나로</b> 모으고 서비스는 이것만 부른다 — 매핑이 두 벌이면 한쪽에만 필드를 추가했을 때
     * 다른 쪽이 그것을 null 로 덮어, 새 주소 필드가 조용히 사라진다.
     *
     * <p>[JA] DTO から新しい配送先を作る — <b>マッピングがある唯一の場所</b>。
     * マッピングを<b>ここ一つ</b>に集め、サービスはこれだけを呼ぶ — マッピングが二つあると片方にだけフィールドを足したとき
     * もう片方がそれを null で上書きし、新しい住所フィールドが黙って消える。
     */
    public static ShippingAddress from(AddressDto src) {
        ShippingAddress address = ShippingAddress.builder()
                .active(src.isActive())
                .build();
        address.applyFrom(src);
        return address;
    }

    /**
     * 주소 값을 DTO 에서 덮어쓴다 — <b>수정</b>이 쓴다. {@link #from} 도 이것을 부른다.
     *
     * <p>필드 목록은 여기 한 곳뿐이다. 수정 경로를 따로 나열하면 {@code from} 과 짝을 맞춰야
     * 하고, 한쪽만 고치는 날 새 항목이 수정에서 조용히 빠진다.
     *
     * <p>{@code active}(기본 배송지) 는 <b>건드리지 않는다.</b> 그것은 주소의 내용이 아니라
     * 이 사용자의 선택이고, 바꾸는 길은 {@code selectShipAddress} 하나다. 수정 폼이 보낸
     * 값으로 기본 배송지가 슬쩍 바뀌면 다음 주문이 엉뚱한 곳으로 간다.
     *
     * <p>[JA] 住所の値を DTO から上書きする — 修正が使う。{@link #from} もこれを呼ぶ。
     * フィールド一覧はここ一か所だけである。修正経路を別に並べると {@code from} と対を合わせる必要があり、片方だけ
     * 直した日に新しい項目が修正から静かに抜ける — 以前の deepCopy がその形だった。
     * {@code active}(既定の配送先)には触れない。それは住所の内容ではなくこのユーザーの選択であり、変える道は
     * {@code selectShipAddress} 一つである。修正フォームが送った値で既定の配送先がこっそり変わると、次の注文が
     * とんでもない所へ行く。
     */
    public void applyFrom(AddressDto src) {
        this.address1 = src.getAddress1();
        this.address2 = src.getAddress2();
        this.city = src.getCity();
        this.state = src.getState();
        this.country = src.getCountry();
        this.firstname = src.getFirstname();
        this.lastname = src.getLastname();
        this.phoneNumber = src.getPhoneNumber();
        this.zipCode = src.getZipCode();
    }

           
}
