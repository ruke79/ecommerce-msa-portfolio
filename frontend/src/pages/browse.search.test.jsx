import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, RouterProvider } from "react-router-dom";

import Browse, { loader } from "pages/browse";
import Search, { resetSearchCategoriesForTest } from "pages/header/Search";
import { withI18n } from "i18n/testing";

// jsdom 에는 fetch 의 Request 가 없다 — 데이터 라우터가 loader 에 넘길 만큼만 채운다(browse.navigation.test 와 같다).
// [JA] jsdom には fetch の Request がない — データルーターが loader に渡す分だけ満たす(browse.navigation.test と同じ)。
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

// 머리글은 실제 검색창으로 바꿔 끼운다 — 데스크톱 검색창은 화면의 searchHandler 를 받고, 휴대폰 검색창은 받지 않는다
// (Header.jsx 와 같은 모양). 그 둘이 이 시험의 주인공이다.
// [JA] ヘッダーは実際の検索欄に差し替える — デスクトップは searchHandler を受け取り、スマホは受け取らない(Header.jsx と同じ)。
jest.mock("pages/header/Header", () => {
    const { default: RealSearch } = jest.requireActual("pages/header/Search");
    return ({ searchHandler }) => (
        <div>
            <div data-testid="desktop"><RealSearch searchHandler={searchHandler} /></div>
        </div>
    );
});
jest.mock("components/home/ProductCard", () => ({ product }) => <div data-testid="card">{product.name}</div>);
jest.mock("hook/hooks", () => ({ useInfiniteScroll: () => ({ current: null }) }));
jest.mock("util/api", () => ({ getRequest: jest.fn(), isAbortedRequest: () => false }));
jest.mock("util/searchLog", () => ({ recordSearch: jest.fn() }));
const { recordSearch } = require("util/searchLog");
const { getRequest } = require("util/api");

const CATEGORIES = [
    { id: "1", name: "푸드" },
    { id: "2", name: "책" },
];
const ALL = [
    { name: "푸드-라면", category: "1" },
    { name: "푸드-과자", category: "1" },
    { name: "책-소설", category: "2" },
    { name: "R&B 앨범", category: "2" },
];

/**
 * 가짜 catalog 검색 — 서버처럼 검색어(이름 부분 일치) · 카테고리로 거른다. 검색어 자리가 문자열이 아니면({}) 검색어 없음.
 * [JA] 偽の catalog 検索 — 検索語(名前の部分一致) · カテゴリで絞る。
 */
function serve() {
    getRequest.mockImplementation((url, options) => {
        // 헤더 검색창의 카테고리 목록(Search 의 loadSearchCategories) [JA] ヘッダー検索欄のカテゴリー一覧
        if (url.endsWith("/api/category/categories")) {
            return Promise.resolve({ status: 200, data: CATEGORIES.map((c) => ({ id: Number(c.id), name: c.name })) });
        }
        const { params } = options;
        const search = typeof params.search === "string" ? params.search : "";
        const category = typeof params.category === "string" ? params.category : "";
        const hits = ALL.filter((p) => (!search || p.name.includes(search)) && (!category || p.category === category));
        return new Promise((resolve) => setTimeout(() => resolve({
            status: 200,
            data: {
                product: { content: hits.map((p, i) => ({ id: `${p.name}-${i}`, name: p.name, skus: [] })) },
                totalProducts: hits.length,
                categories: CATEGORIES, subCategories: [], details: [], brandsDB: [], sizes: [], colors: [],
            },
        }), 20));
    });
}

/** 휴대폰 검색창은 머리글 밖의 다른 자리(Header 의 md:hidden 줄) — 여기서는 화면 위에 따로 둔다. [JA] 携帯の検索欄はヘッダー外の別の場所(Header の md:hidden の行) — ここでは画面の上に別に置く。 */
function renderAt(url) {
    const router = createMemoryRouter([{
        path: "/browse",
        element: <><div data-testid="mobile"><Search /></div><Browse /></>,
        loader,
    }], { initialEntries: [url] });
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(withI18n(
        <QueryClientProvider client={client}>
            <RouterProvider router={router} />
        </QueryClientProvider>,
    ));
    return router;
}

const cards = () => screen.queryAllByTestId("card").map((c) => c.textContent).sort();
const box = (where) => screen.getByTestId(where).querySelector("input");
const lastParams = () => getRequest.mock.calls.filter((c) => c[1]?.params).at(-1)[1].params;
// 메뉴는 모아 보낸다(FILTER_DEBOUNCE_MS 250ms) — 그 뒤 서버(30ms)까지 기다린다
// [JA] メニューはまとめて送る(FILTER_DEBOUNCE_MS 250ms) — その後サーバー(30ms)まで待つ
const settle = () => act(() => new Promise((r) => setTimeout(r, 400)));
const menu = (name) => screen.getAllByText(name).at(-1);
const type = (where, value) => fireEvent.change(box(where), { target: { value } });
const submit = (where) => fireEvent.submit(box(where).closest("form"));
const names = (...xs) => xs.sort();

beforeEach(() => {
    jest.clearAllMocks();
    resetSearchCategoriesForTest();
    serve();
});

/**
 * 검색 흐름 — 검색창 · 주소 · 요청 · 결과가 서로 어긋나지 않는다.
 *
 * <p>🐛 2026-11-27 운영 녹화(휴대폰): 없는 상품을 검색(0건) → 검색어를 지움 → 카테고리를 눌러도 0건. 지운 검색어가
 * 주소에 남아 카테고리 요청에 같이 실렸다(+ 휴대폰 검색창은 /browse 에서 TypeError 로 아무 일도 하지 않았다).
 * 이 파일은 검색창 하나가 아니라 <b>화면 전체</b>(검색창 → 주소 → loader · 쿼리 → 요청 → 카드)를 본다.
 *
 * <p>[JA] 検索の流れ — 検索欄 · アドレス · リクエスト · 結果がずれない。録画のバグ(消した検索語が残りカテゴリでも 0 件)を
 *      画面全体(検索欄 → アドレス → loader · クエリ → リクエスト → カード)で見る。
 */
describe.each([["mobile"], ["desktop"]])("검색 흐름 — %s 검색창", (where) => {
    it("🔴 녹화 그대로: 없는 검색어 0건 → 검색어 지움 → 카테고리를 누르면 그 카테고리 상품(요청에 검색어 없음)", async () => {
        const router = renderAt("/browse");
        await waitFor(() => expect(cards()).toHaveLength(ALL.length));

        type(where, "dgwxv");
        submit(where);
        await settle();
        expect(lastParams().search).toBe("dgwxv");
        expect(cards()).toEqual([]);

        type(where, "");
        await settle();
        expect(router.state.location.search).not.toContain("search");

        fireEvent.click(menu("푸드"));
        await settle();
        expect(lastParams().search).toEqual({});
        expect(lastParams().category).toBe("1");
        expect(cards()).toEqual(names("푸드-라면", "푸드-과자"));
    });

    it("검색어가 남아 있으면 카테고리는 그 안에서 좁힌다(지우지 않은 경우 — 의도한 동작)", async () => {
        renderAt("/browse");
        await waitFor(() => expect(cards()).toHaveLength(ALL.length));

        type(where, "라면");
        submit(where);
        await settle();
        fireEvent.click(menu("푸드"));
        await settle();

        expect(lastParams().search).toBe("라면");
        expect(lastParams().category).toBe("1");
        expect(cards()).toEqual(["푸드-라면"]);
    });

    it("🔴 전체 해제는 검색어도 지운다 — 주소 · 요청 · 검색창 글자 모두", async () => {
        const router = renderAt("/browse?search=dgwxv&category=1");
        await waitFor(() => expect(box(where)).toHaveValue("dgwxv"));

        fireEvent.click(screen.getByRole("button", { name: /전체/ }));
        await settle();

        expect(router.state.location.search).toBe("");
        expect(lastParams().search).toEqual({});
        expect(box(where)).toHaveValue("");
        expect(cards()).toHaveLength(ALL.length);
    });

    it("🔴 & 가 든 검색어도 그대로 요청에 실린다(다른 파라미터로 잘리지 않는다)", async () => {
        renderAt("/browse");
        await waitFor(() => expect(cards()).toHaveLength(ALL.length));

        type(where, "R&B");
        submit(where);
        await settle();

        expect(lastParams().search).toBe("R&B");
        expect(cards()).toEqual(["R&B 앨범"]);
    });

    it("공백만 넣고 검색하면 검색 조건 없음 — 전체가 나온다", async () => {
        const router = renderAt("/browse?search=dgwxv");
        // 처음 그리기 전에도 카드는 0 이다 — 검색창이 뜨고 요청이 끝난 뒤를 기다린다
        // [JA] 最初に描く前もカードは 0 — 検索欄が出て要求が終わった後を待つ
        await waitFor(() => expect(box(where)).toHaveValue("dgwxv"));
        await settle();
        expect(cards()).toEqual([]);

        type(where, "   ");
        submit(where);
        await settle();

        expect(router.state.location.search).not.toContain("search");
        expect(cards()).toHaveLength(ALL.length);
    });

    it("뒤로 가면 앞의 검색어가 검색창 · 결과에 함께 돌아온다", async () => {
        const router = renderAt("/browse?search=라면");
        await waitFor(() => expect(cards()).toEqual(["푸드-라면"]));

        type(where, "소설");
        submit(where);
        await settle();
        expect(cards()).toEqual(["책-소설"]);

        await act(() => router.navigate(-1));
        await settle();
        expect(box(where)).toHaveValue("라면");
        expect(cards()).toEqual(["푸드-라면"]);
    });
});

describe("검색 흐름 — 두 검색창이 함께 있을 때", () => {
    it("🔴 한쪽에서 검색하면 다른 쪽 검색창 글자도 같아진다(옛 글자가 남아 다시 보내지는 일 없음)", async () => {
        renderAt("/browse");
        await waitFor(() => expect(cards()).toHaveLength(ALL.length));

        type("desktop", "라면");
        submit("desktop");
        await settle();

        expect(box("mobile")).toHaveValue("라면");
    });
});

/**
 * 짧은 이름 검색어(1 ~ 2 글자)가 서버의 시간 상한을 넘으면 200 · 빈 결과 · searchTimedOut — 화면은 '없음' 이 아니라 '더 길게'.
 * 🐛 2026-11-28 운영 HAR: 일본어 두 글자 검색이 5초 뒤 503(오류 화면)이었다.
 * [JA] 短い名前検索語が時間上限を超えたら 200 · 空 · searchTimedOut — 画面は「なし」ではなく「もっと長く」。
 */
describe("짧은 이름 검색어의 시간 초과", () => {
    it("🔴 searchTimedOut 이면 '더 길게' 안내 — 보통의 0건은 '없음'", async () => {
        getRequest.mockImplementation((url, options) => {
        // 헤더 검색창의 카테고리 목록(Search 의 loadSearchCategories) [JA] ヘッダー検索欄のカテゴリー一覧
        if (url.endsWith("/api/category/categories")) {
            return Promise.resolve({ status: 200, data: CATEGORIES.map((c) => ({ id: Number(c.id), name: c.name })) });
        }
        const { params } = options;
            const search = typeof params.search === "string" ? params.search : "";
            return Promise.resolve({
                status: 200,
                data: {
                    product: { content: [] }, totalProducts: 0, searchTimedOut: search.length > 0 && search.length < 3,
                    categories: CATEGORIES, subCategories: [], details: [], brandsDB: [], sizes: [], colors: [],
                },
            });
        });
        renderAt("/browse?search=%E8%B2%A1%E5%B8%83");
        expect(await screen.findByText(/3 文字以上|세 글자 이상/)).toBeInTheDocument();
        expect(screen.queryByText(/条件に合う商品はありません|조건에 맞는 상품이 없습니다/)).toBeNull();
    });
});

/**
 * 검색 상한(5초)을 넘은 검색(too_slow — 좁은 가격 띠 · 드문 조합)은 200 · 빈 결과 · searchTimedOut — 화면은 '조건을 바꿔 보세요'.
 * 🐛 2026-12-05 운영 PostgreSQL 최종 측정: 좁은 가격 띠 20줄 중 19줄이 5초 503(오류 화면)이었다(docs/111 §3).
 * [JA] 検索上限を超えた検索は 200 · 空 · too_slow — 画面は「条件を変えて」。
 */
describe("검색 상한을 넘은 검색", () => {
    it("🔴 too_slow 이면 '조건을 바꿔' 안내 — '없음' · '더 길게' 가 아니다", async () => {
        getRequest.mockImplementation((url) => {
            if (url.endsWith("/api/category/categories")) {
                return Promise.resolve({ status: 200, data: CATEGORIES.map((c) => ({ id: Number(c.id), name: c.name })) });
            }
            return Promise.resolve({
                status: 200,
                data: {
                    product: { content: [] }, totalProducts: 0, searchTimedOut: true, timeoutReason: "too_slow",
                    categories: CATEGORIES, subCategories: [], details: [], brandsDB: [], sizes: [], colors: [],
                },
            });
        });
        renderAt("/browse?category=1&lowPrice=301&highPrice=301.99");
        expect(await screen.findByText(/価格の範囲を広げる|가격 범위를 넓히거나/)).toBeInTheDocument();
        expect(screen.queryByText(/条件に合う商品はありません|조건에 맞는 상품이 없습니다/)).toBeNull();
        expect(screen.queryByText(/3 文字以上|세 글자 이상/)).toBeNull();
    });
});

/**
 * 검색 기록 비컨(docs/103 §3) — 이름 검색의 첫 쪽을 받으면 검색어 · 결과 수를 한 번 넘긴다. 검색어 없는 목록은 세지 않는다.
 * [JA] 検索ログのビーコン — 名前検索の最初のページを受けたら語 · 件数を一回渡す。検索語のない一覧は数えない。
 */
describe("검색 기록", () => {
    it("🔴 검색 결과(0건 포함)를 받으면 한 번 — 같은 주소로 다시 그려도 다시 세지 않는다", async () => {
        const router = renderAt("/browse");
        await waitFor(() => expect(cards()).toHaveLength(ALL.length));
        expect(recordSearch).not.toHaveBeenCalled();

        type("desktop", "dgwxv");
        submit("desktop");
        await settle();
        expect(recordSearch).toHaveBeenLastCalledWith("dgwxv", 0);

        type("desktop", "푸드");
        submit("desktop");
        await settle();
        await settle();
        expect(recordSearch).toHaveBeenLastCalledWith("푸드", 2);
        // 같은 주소로 다시 이동(새로고침 · 같은 링크) — 다시 세지 않는다
        // [JA] 同じアドレスへもう一度移動(再読み込み · 同じリンク) — 数え直さない
        await act(() => router.navigate(router.state.location.pathname + router.state.location.search));
        await settle();
        await settle();
        expect(recordSearch.mock.calls.filter((c) => c[0] === "푸드")).toHaveLength(1);
    });
});

/**
 * 0건 검색을 서버가 해석해 다시 찾은 결과 — 조건을 보이고, '검색어 그대로' 는 그 검색어에만 걸린다(docs/103 단계 1).
 * [JA] 0 件の検索をサーバーが解釈して探し直した結果 — 条件を見せ、「そのまま検索」はその検索語だけに効く。
 */
describe.each([["mobile"], ["desktop"]])("해석한 검색 — %s 검색창", (where) => {
    beforeEach(() => {
        const plain = getRequest.getMockImplementation();
        getRequest.mockImplementation(async (url, options) => {
            const r = await plain(url, options);
            const p = options?.params;
            if (p?.search === "매운거" && !p.exact) {
                r.data.product.content = [{ id: "u1", name: "푸드-라면", skus: [] }];
                r.data.totalProducts = 1;
                r.data.understood = { productTypes: ["Instant Noodles"], colorFamilies: [], sizes: [], priceMin: null, priceMax: null };
            }
            return r;
        });
    });

    it("🔴 조건을 보이고, 끄면 exact 로 다시 찾고, 검색어를 바꾸면 exact 가 풀린다", async () => {
        const router = renderAt("/browse?search=매운거");
        await waitFor(() => expect(cards()).toEqual(["푸드-라면"]));
        expect(screen.getByTestId("browse-understood").textContent).toContain("Instant Noodles");
        expect(lastParams().exact).toBeUndefined();

        fireEvent.click(screen.getByRole("button", { name: "검색어 그대로 찾기" }));
        await settle();
        expect(lastParams().exact).toBe(true);
        expect(cards()).toEqual([]);
        expect(screen.queryByTestId("browse-understood")).toBeNull();

        type(where, "소설");
        submit(where);
        await settle();
        expect(router.state.location.search).not.toContain("exact");
        expect(lastParams().exact).toBeUndefined();
        expect(cards()).toEqual(["책-소설"]);
    });
});
