import { Link } from "react-router-dom";
import { useEffect, useMemo, useState } from "react";

import BreadCrumb from "./BreadCrumb";
import Infos from "./Infos";
import ShippingInfo from "./ShippingInfo";
import MainSwiper from "./MainSwiper";
import Reviews from "./reviews/Reviews";
import SimilarSwiper from "./SimilarSwiper";
import { useFetchReviews } from "hook/hooks";




/** 별점 막대 다섯 개(5 → 1) — 칸 n 은 별점 n 이상 n+1 미만(서버 starCounts, 길이 6). */
// [JA] 評点バー五本(5 → 1) — 枠 n は評点 n 以上 n+1 未満(サーバーの starCounts、長さ 6)。
export const ratingBars = (data) => {
    const total = data?.total ?? 0;
    const counts = data?.starCounts ?? [];
    return [5, 4, 3, 2, 1].map((star) => ({
        percentage: (total > 0 ? ((counts[star] ?? 0) * 100) / total : 0).toFixed(1),
    }));
};

const pageCountOf = (data) => (data && data.size > 0 ? Math.ceil(data.total / data.size) : 0);

const ProductPage = ({ product }) => {
    const [activeImg, setActiveImg] = useState("");

    // 리뷰는 쪽으로 받는다(docs/122 R1) — 총수 · 평균 · 별점 분포는 서버가 상품 전체로 센 값이다.
    // [JA] レビューはページで受け取る(docs/122 R1) — 総数 · 平均 · 評点分布はサーバーが商品全体で数えた値。
    const [reviewPage, setReviewPage] = useState(0);
    const { reviews, isPending, updateFetchReviews } = useFetchReviews(product.id, reviewPage);

    // 🐛 예전: 받은 응답 객체(reviews)의 .length 로 나눠(객체라 undefined) 별점 막대가 늘 0% 였다 — 그리고 effect 에서 product prop 을 고쳤다.
    // [JA] 🐛 以前: 受け取った応答オブジェクトの .length で割っていた(オブジェクトなので undefined)ため評点バーが常に 0% だった — さらに effect で product prop を書き換えていた。
    const ratings = useMemo(() => ratingBars(reviews), [reviews]);

    // 다른 상품으로 옮기면 첫 쪽부터.
    // [JA] 別の商品に移ったら最初のページから。
    useEffect(() => {
        setReviewPage(0);
    }, [product.id]);

    useEffect(() => {

        window.scrollTo({ top: 0, left: 0, behavior: 'auto' });

    }, []);

    if (isPending) return;

    return (
        <div className="w-full bg-white h-auto px-3 mb-6 md:px-2">
            <BreadCrumb
                category={product.category}
                subCategories={product.subCategories}
            />
            <div className="grid grid-row-8 md:grid-cols-8 gap-4">
                <MainSwiper images={product.images} activeImg={activeImg} />
                <Infos product={product} num_reviews={reviews?.total} setActiveImg={setActiveImg} />
                <ShippingInfo product={product} />
            </div>

            <div className="mt-2 mx-auto w-full md:w-4/5 p-2 border rounded-lg">
                <SimilarSwiper />
            </div>
            <Reviews
                product={product}
                num_reviews={reviews?.total}
                userReviews={reviews?.reviews}
                average={reviews?.average}
                ratings={ratings}
                mine={reviews?.mine}
                page={reviewPage}
                pageCount={pageCountOf(reviews)}
                onPageChange={setReviewPage}
                updateReviews={updateFetchReviews}
            />
        </div>
    );
};

export default ProductPage;
