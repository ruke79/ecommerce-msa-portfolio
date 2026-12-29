import { render, screen } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

import Products from "pages/admin/ProductList";
import { getAdminProducts } from "util/api";
import { withI18n } from "i18n/testing";

jest.mock("util/api");
jest.mock("components/admin/Product", () => () => null);
jest.mock("hook/hooks", () => ({ useInfiniteScroll: () => () => {} }));

const show = () => render(withI18n(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <Products />
    </QueryClientProvider>,
));

/**
 * 큰 상품 표는 서버가 세지 않고 추정값을 준다 — 정확한 수처럼 보이면 안 된다.
 * [JA] 大きい商品表はサーバーが推定値を返す — 正確な数のように見せない。
 */
describe("관리자 상품 목록의 전체 개수", () => {
    it("추정값이면 '약' 을 붙이고, 센 값이면 그대로 보인다", async () => {
        getAdminProducts.mockResolvedValue({ contents: [{ id: "1" }], totalElements: 2000138, totalEstimated: true, nextCursor: -1 });
        const { unmount } = show();
        expect(await screen.findByText(/전체 약 2,?000,?138개/)).toBeInTheDocument();
        unmount();

        getAdminProducts.mockResolvedValue({ contents: [{ id: "1" }], totalElements: 3, totalEstimated: false, nextCursor: -1 });
        show();
        expect(await screen.findByText("전체 3개")).toBeInTheDocument();
    });
});
