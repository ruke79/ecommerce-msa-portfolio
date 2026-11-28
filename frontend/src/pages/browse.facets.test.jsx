import { act, render, screen } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryRouter, RouterProvider } from "react-router-dom";

import Browse, { loader } from "pages/browse";
import { withI18n } from "i18n/testing";

// jsdom 에는 fetch 의 Request 가 없다 — 데이터 라우터가 loader 에 넘길 요청(주소 · 신호)만 채운다(browse.navigation.test 와 같다).
// [JA] jsdom には fetch の Request がない — データルーターが loader に渡す要求(アドレス · シグナル)だけを満たす(browse.navigation.test と同じ)。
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

jest.mock("pages/header/Header", () => () => null);
jest.mock("components/home/ProductCard", () => ({ product }) => <div data-testid="card">{product.name}</div>);
jest.mock("hook/hooks", () => ({ useInfiniteScroll: () => ({ current: null }) }));
jest.mock("util/api", () => ({ getRequest: jest.fn(), isAbortedRequest: () => false }));
const { getRequest } = require("util/api");

/**
 * 2026-11-26 운영 화면 녹화(검색 버그)에서 본 두 가지.
 *
 * <p>① 사이즈 메뉴 첫 칸이 이름 없는 체크박스 — 사이즈가 하나뿐인 상품의 사이즈(NULL · '')가 메뉴에 실려 왔다. 누르면
 * {@code ?size=null} 로 검색돼 0건 · 메뉴가 모두 비었다.
 * <p>② 스크롤하면 옆 메뉴가 위쪽 카테고리 버튼 위에 겹쳐 그려졌다 — 고정할지를 기동 때 한 번 잰 높이로 판정했다.
 *
 * <p>[JA] 本番の画面録画で見た二つ: サイズメニューの名前のない欄(押すと ?size=null で 0 件)、スクロールでサイドメニューが
 * カテゴリーボタンの上に重なる。
 */
function serve(response) {
    getRequest.mockResolvedValue({
        status: 200,
        data: {
            product: { content: [{ id: "p1", name: "상품", skus: [] }] },
            totalProducts: 1,
            categories: [{ id: "1", name: "fashion" }], subCategories: [], details: [], brandsDB: [], sizes: [], colors: [],
            ...response,
        },
    });
}

async function renderAt(url) {
    const router = createMemoryRouter([{ path: "/browse", element: <Browse />, loader }], { initialEntries: [url] });
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const view = render(withI18n(
        <QueryClientProvider client={client}>
            <RouterProvider router={router} />
        </QueryClientProvider>,
    ));
    await screen.findAllByTestId("card");
    return view;
}

beforeEach(() => {
    jest.clearAllMocks();
});

describe("사이즈 · 색상 메뉴 — 빈 값은 그리지 않는다", () => {
    it("NULL · '' · 공백 사이즈는 체크박스가 되지 않는다", async () => {
        serve({ sizes: [null, "", "  ", "M", "M", "L"] });
        await renderAt("/browse");

        const sizeBoxes = screen.getAllByRole("checkbox").filter((b) => b.name === "size");
        expect(sizeBoxes.map((b) => b.id)).toEqual(["M", "L"]);
    });

    it("빈 색상은 동그라미가 되지 않는다", async () => {
        serve({ colors: [null, "", "#ff0000"] });
        const { container } = await renderAt("/browse");

        const swatches = [...container.querySelectorAll("button.rounded-full")];
        expect(swatches.map((b) => b.style.background)).toEqual(["rgb(255, 0, 0)"]);
    });
});

describe("옆 메뉴 고정 — 카테고리 버튼 줄이 화면 위로 지나간 뒤에만", () => {
    let rowBottom;
    let rectSpy;
    let rafSpy;

    beforeEach(() => {
        rowBottom = 300;
        // 버튼 줄(그리고 다른 모든 요소)의 지금 위치. jsdom 은 배치를 하지 않으므로 값을 정해 준다.
        // [JA] ボタン列(と他のすべての要素)の今の位置。jsdom は配置をしないので値を決めて渡す。
        rectSpy = jest.spyOn(Element.prototype, "getBoundingClientRect")
            .mockImplementation(() => ({ top: rowBottom - 40, bottom: rowBottom, left: 0, right: 0, width: 0, height: 40, x: 0, y: 0 }));
        rafSpy = jest.spyOn(window, "requestAnimationFrame").mockImplementation((cb) => { cb(0); return 1; });
    });

    afterEach(() => {
        Object.defineProperty(window, "scrollY", { value: 0, configurable: true });
        rectSpy.mockRestore();
        rafSpy.mockRestore();
    });

    const sidebar = (container) => container.querySelector(".h-\\[680px\\]");
    // 스크롤 위치(scrollY)와 버튼 줄의 위치를 함께 정한다 — 녹화의 상황은 '많이 내려왔는데 버튼 줄은 아직 보인다'(버튼 줄이 나중에 생겼다).
    // [JA] スクロール位置(scrollY)とボタン列の位置を一緒に決める — 録画の状況は「かなり下がったがボタン列はまだ見える」。
    const scrollTo = (bottom, y) => act(() => {
        rowBottom = bottom;
        Object.defineProperty(window, "scrollY", { value: y, configurable: true });
        window.dispatchEvent(new Event("scroll"));
    });

    it("버튼 줄이 보이는 동안은 고정하지 않고, 지나가면 고정한다(배경 · 위 겹침 순서와 함께)", async () => {
        serve({});
        const { container } = await renderAt("/browse");
        expect(sidebar(container).className).not.toContain("md:fixed");

        scrollTo(300, 900);
        // 스크롤은 900px 내려왔지만 버튼 줄이 아직 보인다 — 고정하면 버튼 위에 겹친다(옛 판정: 스크롤 위치 > 기동 때 잰 높이)
        // [JA] 900px スクロールしたがボタン列はまだ見える — 固定するとボタンの上に重なる(古い判定: スクロール位置 > 起動時に測った高さ)
        expect(sidebar(container).className).not.toContain("md:fixed");

        scrollTo(-1, 1200);
        expect(sidebar(container).className).toContain("md:fixed");
        expect(sidebar(container).className).toContain("md:bg-slate-100");

        scrollTo(10, 300);
        expect(sidebar(container).className).not.toContain("md:fixed");
    });
});
