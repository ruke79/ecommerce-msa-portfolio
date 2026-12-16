import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";

import Reviews from "components/product/reviews/Reviews";
import Table from "components/product/reviews/Table";
import { ratingBars } from "components/product/ProductPage";
import { withI18n } from "i18n/testing";
import api, { getReviews } from "util/api";

const mockAddReviewProps = jest.fn();
jest.mock("store/AuthContext", () => ({ useAuthContext: () => ({ token: "t" }) }));
jest.mock("components/product/reviews/Review", () => (props) => {
    mockAddReviewProps(props);
    return null;
});

const review = (id, over = {}) => ({
    reviewId: String(id), rating: 4, review: "ok", reviewedBy: { name: "u" + id, image: null },
    likeCount: 0, likedByMe: false, ...over,
});

beforeEach(() => jest.clearAllMocks());

/** 리뷰 목록은 서버가 쪽으로 나눈다(docs/122 R1) — 리뷰 5,000건 상품에 전부를 받다 서버가 OOMKilled 됐다. */
// [JA] レビュー一覧はサーバーがページに分ける(docs/122 R1) — 5,000 件の商品で全件を受け取りサーバーが OOMKilled した。
describe("리뷰 목록 — 서버 쪽 나눔", () => {
    it("🔴 목록은 쪽 경로로 묻는다 — 전부를 받는 옛 경로가 아니다", async () => {
        const get = jest.spyOn(api, "get").mockResolvedValue({ data: {} });
        await getReviews("42", 3);
        expect(get.mock.calls[0][0]).toBe("/user-service/api/review/reviews/42/page?page=3&size=5");
        get.mockRestore();
    });

    it("🔴 별점 막대는 서버가 센 분포로 — 예전에는 늘 0% 였다", () => {
        const bars = ratingBars({ total: 10, starCounts: [0, 1, 0, 2, 3, 4] });
        expect(bars.map((b) => b.percentage)).toEqual(["40.0", "30.0", "20.0", "0.0", "10.0"]);
        expect(ratingBars(undefined).map((b) => b.percentage)).toEqual(["0.0", "0.0", "0.0", "0.0", "0.0"]);
    });

    it("🔴 쪽 단추를 누르면 그 쪽(0 부터)을 부탁한다 — 예전 jump 는 늘 끝쪽으로 갔다", () => {
        const onPageChange = jest.fn();
        render(withI18n(
            <MemoryRouter>
                <Table reviews={[review(1)]} page={0} pageCount={4} onPageChange={onPageChange}
                    allSizes={[]} colors={[]} onLikeChange={jest.fn()} />
            </MemoryRouter>
        ));

        fireEvent.click(screen.getByRole("button", { name: /page 2/i }));

        expect(onPageChange).toHaveBeenCalledWith(1);
    });

    it("🔴 내 리뷰가 이 쪽에 없어도 쓰기 폼은 '고치기' 대상으로 받는다", () => {
        const mine = review(9, { mine: true });
        render(withI18n(
            <MemoryRouter>
                <Reviews product={{ id: "1", rating: 0, allSizes: [], colors: [] }} num_reviews={30}
                    userReviews={[review(1), review(2)]} average={3.5} mine={mine}
                    page={2} pageCount={6} onPageChange={jest.fn()} updateReviews={jest.fn()} />
            </MemoryRouter>
        ));

        expect(mockAddReviewProps).toHaveBeenLastCalledWith(expect.objectContaining({ myReview: mine }));
        expect(screen.getByText("3.50")).toBeInTheDocument();   // 평균은 서버 값 — 이 쪽 두 건의 평균(4)이 아니다
        // [JA] 平均はサーバーの値 — このページ二件の平均(4)ではない。
    });
});
