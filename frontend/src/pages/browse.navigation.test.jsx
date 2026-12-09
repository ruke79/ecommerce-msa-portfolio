import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, RouterProvider } from "react-router-dom";

import Browse, { loader } from "pages/browse";
import { withI18n } from "i18n/testing";

// jsdom 에는 fetch 의 Request 가 없다 — 데이터 라우터는 loader 에 넘길 요청(주소 · 신호)만 만든다. 그만큼만 채운다.
// [JA] jsdom には fetch の Request がない — データルーターは loader に渡すリクエスト(アドレス · シグナル)だけを作る。その分だけ埋める。
if (typeof global.Request === "undefined") {
    global.Request = class {
        constructor(input, init = {}) {
            this.url = String(input);
            this.method = init.method ?? "GET";
            this.signal = init.signal ?? new AbortController().signal;
            this.headers = new Headers(init.headers);
        }
    };
}
if (typeof global.Headers === "undefined") {
    global.Headers = class { constructor() { this.m = new Map(); } get(k) { return this.m.get(k) ?? null; } set(k, v) { this.m.set(k, v); } };
}

// 화면 바깥(머리글 · 카드 · 무한 스크롤 감시)은 덜어 낸다 — 이 테스트가 보는 것은 "어느 조건의 결과가 그려지는가" 하나다.
// [JA] 画面の外側(ヘッダー · カード · 無限スクロールの監視)は取り除く — このテストが見るのは「どの条件の結果が描かれるか」一つである。
jest.mock("pages/header/Header", () => () => null);
jest.mock("components/home/ProductCard", () => ({ product }) => <div data-testid="card">{product.name}</div>);
jest.mock("hook/hooks", () => ({ useInfiniteScroll: () => ({ current: null }) }));
jest.mock("util/api", () => ({ getRequest: jest.fn(), isAbortedRequest: () => false }));
const { getRequest } = require("util/api");

const CATEGORIES = [
    { id: "1", name: "푸드" },
    { id: "2", name: "책" },
];
const PRODUCTS = {
    "": ["푸드-새것", "책-새것", "가전-새것"],
    1: ["푸드-라면", "푸드-과자"],
    2: ["책-소설", "책-만화"],
};

/** 카테고리마다 다른 결과를 늦게(서버처럼) 돌려준다. */
// [JA] カテゴリごとに違う結果を遅れて(サーバーのように)返す。
function serve() {
    getRequest.mockImplementation((_url, { params }) => {
        const key = typeof params.category === "string" ? params.category : "";
        const names = PRODUCTS[key];
        return new Promise((resolve) => setTimeout(() => resolve({
            status: 200,
            data: {
                product: { content: names.map((name, i) => ({ id: `${key}-${i}`, name, skus: [] })) },
                totalProducts: names.length,
                categories: CATEGORIES, subCategories: [], details: [], brandsDB: [], sizes: [], colors: [],
            },
        }), 30));
    });
}

function renderAt(url) {
    const router = createMemoryRouter([{ path: "/browse", element: <Browse />, loader }], { initialEntries: [url] });
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(withI18n(
        <QueryClientProvider client={client}>
            <RouterProvider router={router} />
        </QueryClientProvider>,
    ));
    return router;
}

const cards = () => screen.queryAllByTestId("card").map((c) => c.textContent);
// 왼쪽 메뉴의 카테고리 — 이름은 위쪽 경로 표시 · 버튼 줄에도 나오니 마지막(메뉴)을 누른다.
// [JA] 左メニューのカテゴリ — 名前は上部のパンくず · ボタン行にも出るので最後(メニュー)を押す。
const menu = (name) => screen.getAllByText(name).at(-1);

beforeEach(() => {
    jest.clearAllMocks();
    serve();
});

/**
 * 🐛 2026-10-24 운영: "전체 클리어 했는데 푸드만 보이고, 푸드를 누르면 책만 보인다" — 화면이 언제나 <b>바로 앞 조건의 결과</b>를 그렸다.
 *
 * <p>필터 핸들러가 {@code useSearchParams()} 의 객체를 제자리에서 바꾼 뒤 이동했다. 그 객체는 지금 주소의 것이라, 이동(loader)이
 * 끝나기 전 다시 그릴 때(이동 중 표시) 쿼리 키는 <b>새 조건</b>이 되는데 {@code initialData} 는 아직 <b>앞 조건</b>의 loader
 * 결과다 — 새 키에 앞 결과가 담기고 staleTime(60초) 동안 그대로 보였다.
 *
 * <p>[JA] フィルター操作で useSearchParams() のオブジェクトをその場で書き換えてから遷移していた。遷移中の再描画でクエリキーは
 * 新しい条件、initialData はまだ前の条件の結果 — 新しいキーに前の結果が入り、60 秒そのまま表示された。
 */
describe("browse — 필터를 바꾸면 그 조건의 결과를 그린다", () => {
    it("🔴 카테고리를 누르면 그 카테고리, 다른 것을 누르면 그것, 전체 해제면 전체", async () => {
        renderAt("/browse");
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[""]));

        fireEvent.click(menu("푸드"));
        await waitFor(() => expect(getRequest).toHaveBeenCalledTimes(2));
        await act(() => new Promise((r) => setTimeout(r, 400)));
        expect(cards()).toEqual(PRODUCTS[1]);

        fireEvent.click(menu("책"));
        await act(() => new Promise((r) => setTimeout(r, 400)));
        expect(cards()).toEqual(PRODUCTS[2]);

        fireEvent.click(screen.getByRole("button", { name: /전체/ }));
        await act(() => new Promise((r) => setTimeout(r, 400)));
        expect(cards()).toEqual(PRODUCTS[""]);
    });

    it("같은 카테고리를 다시 누르면(해제) 전체", async () => {
        const router = renderAt("/browse?category=1");
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[1]));

        fireEvent.click(menu("푸드"));
        await act(() => new Promise((r) => setTimeout(r, 400)));
        expect(router.state.location.search).toBe("");
        expect(cards()).toEqual(PRODUCTS[""]);
    });
});

/**
 * 🔴 2026-12-04 운영: 필터를 바꾸는 동안 목록은 흐려지기만 해 "안 먹었다" 로 보였고, 다시 누른 요청이 검색 자리를 채워 503 이었다.
 * 이동 중에는 목록 위에 '불러오는 중' 을 띄우고, 메뉴는 막지 않는다(마지막 선택이 이긴다). 끝나면 사라진다.
 * [JA] 遷移中は一覧の上に「読み込み中」を出し、メニューは止めない。終われば消える。
 */
describe("browse — 필터를 바꾸는 동안 '불러오는 중'", () => {
    it("🔴 이동 중에만 보이고 끝나면 사라진다 · 그동안 다른 메뉴를 눌러도 마지막 선택의 결과", async () => {
        renderAt("/browse");
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[""]));
        expect(screen.queryByTestId("browse-updating")).toBeNull();

        fireEvent.click(menu("푸드"));
        expect(await screen.findByTestId("browse-updating")).toHaveTextContent("결과를 불러오는 중");
        fireEvent.click(menu("책"));
        await act(() => new Promise((r) => setTimeout(r, 450)));
        expect(cards()).toEqual(PRODUCTS[2]);
        expect(screen.queryByTestId("browse-updating")).toBeNull();
    });
});

/** 서버를 바꾼다 — 브랜드 메뉴 둘(Acme · Zeta), 카테고리 2 는 `busy` 면 503(Retry-After 0.05초). */
// [JA] サーバーを差し替える — ブランドメニュー二つ(Acme · Zeta)、カテゴリ 2 は `busy` なら 503(Retry-After 0.05 秒)。
function serveWith({ busyCategory2 = false } = {}) {
    getRequest.mockImplementation((_url, { params }) => {
        const key = typeof params.category === "string" ? params.category : "";
        if (busyCategory2 && key === "2") {
            const err = Object.assign(new Error("503"), { response: { status: 503, headers: { "retry-after": "0.05" } } });
            return new Promise((_, reject) => setTimeout(() => reject(err), 10));
        }
        const names = PRODUCTS[key];
        return new Promise((resolve) => setTimeout(() => resolve({
            status: 200,
            data: {
                product: { content: names.map((name, i) => ({ id: `${key}-${i}`, name, skus: [] })) },
                totalProducts: names.length,
                categories: CATEGORIES, subCategories: [], details: [], brandsDB: ["Acme", "Zeta"], sizes: [], colors: [],
            },
        }), 30));
    });
}
const searches = () => getRequest.mock.calls.length;
const lastParams = () => getRequest.mock.calls.at(-1)[1].params;

/**
 * 🔴 2026-12-04 운영: 메뉴를 누를 때마다 검색이 하나씩 나갔다 — 화면이 끊은 요청도 서버는 끝까지 돌며 검색 자리를 쥐어, 마지막 검색이 503.
 * 250ms 안에 연달아 누른 것은 모아 마지막 조건 하나만 보낸다. 끝내 실패하면 '상품 없음' 이 아니라 직전 목록 + '붐빔' 안내.
 * [JA] 続けて押したメニューはまとめて最後の条件だけ送る。最終的に失敗したら「商品なし」ではなく直前の一覧 + 混雑の案内。
 */
describe("browse — 모아 보내기 · 끝내 실패하면 직전 목록", () => {
    it("🔴 메뉴를 세 번 연달아 누르면 검색은 한 번 — 마지막 조건", async () => {
        serveWith();
        renderAt("/browse");
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[""]));
        const before = searches();

        fireEvent.click(menu("푸드"));
        fireEvent.click(menu("책"));
        fireEvent.click(menu("푸드"));
        await act(() => new Promise((r) => setTimeout(r, 450)));
        expect(searches() - before).toBe(1);
        expect(lastParams().category).toBe("1");
        expect(cards()).toEqual(PRODUCTS[1]);
    });

    it("🔴 연달아 고른 브랜드 둘이 모두 남는다 — 기다리는 동안의 조건으로 다음 선택을 셈한다", async () => {
        serveWith();
        const router = renderAt("/browse");
        await waitFor(() => expect(screen.getByTitle("Acme")).toBeInTheDocument());

        fireEvent.click(screen.getByTitle("Acme"));
        fireEvent.click(screen.getByTitle("Zeta"));
        await act(() => new Promise((r) => setTimeout(r, 450)));
        expect(new URLSearchParams(router.state.location.search).get("brand")).toBe("Acme_Zeta");
    });

    it("🔴 끝내 503 이면 직전 목록을 두고 '붐빔' 안내 — 검색은 두 번(다시 한 번)뿐, 다시 시도하면 그 조건의 결과", async () => {
        serveWith({ busyCategory2: true });
        renderAt("/browse");
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[""]));
        const before = searches();

        fireEvent.click(menu("책"));
        const alert = await screen.findByTestId("browse-load-failed", {}, { timeout: 2000 });
        expect(alert).toHaveTextContent("검색이 몰려");
        expect(alert).toHaveTextContent("직전 결과");
        expect(cards()).toEqual(PRODUCTS[""]);
        expect(screen.queryByText("조건에 맞는 상품이 없습니다.")).toBeNull();
        await act(() => new Promise((r) => setTimeout(r, 300)));
        expect(searches() - before).toBe(2);

        serveWith();
        fireEvent.click(screen.getByRole("button", { name: "다시 시도" }));
        await waitFor(() => expect(cards()).toEqual(PRODUCTS[2]));
        expect(screen.queryByTestId("browse-load-failed")).toBeNull();
    });
});
