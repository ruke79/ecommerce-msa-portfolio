import ReviewCard from "./ReviewCard";
import { Pagination } from "@mui/material";
import TableHeader from "./TableHeader";

/**
 * 리뷰 한 쪽. 쪽 나눔은 서버가 한다(docs/122 R1) — {@code reviews} 는 이미 이 쪽의 리뷰이고 {@code page} 는 0 부터.
 * 🐛 예전: 리뷰 전부를 받아 화면에서 세 개씩 잘랐다 — 그리고 jump 가 Math.max(쪽, 끝쪽)이라 어느 쪽을 눌러도 끝쪽으로 갔다.
 * [JA] レビュー一ページ。ページ分けはサーバーが行う(docs/122 R1) — reviews は既にこのページのレビューで page は 0 から。
 * 🐛 以前: レビューを全部受け取り画面で三つずつ切っていた — しかも jump が Math.max(ページ, 最終ページ)なので、どこを押しても最終ページへ行った。
 */
const Table = ({ reviews, page = 0, pageCount = 0, onPageChange, allSizes, colors, onLikeChange }) => {
    const handleChange = (e, p) => {
        onPageChange?.(p - 1);
    };

    return (
        <div className="mt-4 flex flex-col">
            <TableHeader
                reviews={reviews}
                allSizes={[{ size: "All" }, ...allSizes]}
                colors={[{ color: "All", image: "" }, ...colors]}
            />
            <div className="my-2">
                {/*
                  * key 는 reviewId 다. 배열 인덱스를 쓰면 페이지를 넘기거나 목록이 바뀔 때
                  * React 가 서로 다른 리뷰를 같은 요소로 취급해, 좋아요 상태(각 카드의
                  * pending 플래그)가 엉뚱한 카드에 남는다.
                  */}
                {/* [JA] key は reviewId である。配列のインデックスを使うと、ページをめくったりリストが変わったときに React が別々のレビューを同じ要素として扱い、いいねの状態(各カードの pending フラグ)が違うカードに残る。 */}
                {reviews.map((review, i) => (
                    <ReviewCard
                        review={review}
                        key={review.reviewId ?? i}
                        onLikeChange={onLikeChange}
                    />
                ))}
            </div>
            <div className="mt-2 ml-auto">
                <Pagination
                    count={pageCount}
                    page={page + 1}
                    shape="rounded"
                    onChange={handleChange}
                />
            </div>
        </div>
    );
};

export default Table;
