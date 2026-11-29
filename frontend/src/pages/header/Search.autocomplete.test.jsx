import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes, useLocation } from "react-router-dom";

import Search, { SUGGEST_DEBOUNCE_MS, resetSearchCategoriesForTest } from "pages/header/Search";
import { withI18n } from "i18n/testing";

jest.mock("util/api", () => ({ getRequest: jest.fn() }));
const { getRequest } = require("util/api");

const suggestCalls = () => getRequest.mock.calls.filter(([url]) => url.startsWith("/autocomplete-service/"));

let answer = (q) => ({ status: 200, data: { q, engine: "trie", suggestions: ["laptop", "lamp", "laptop stand"] } });

beforeEach(() => {
    jest.useFakeTimers();
    resetSearchCategoriesForTest();
    getRequest.mockReset();
    getRequest.mockImplementation((url) => {
        if (url.startsWith("/autocomplete-service/api/suggest")) {
            const q = new URLSearchParams(url.split("?")[1]).get("q");
            return Promise.resolve(answer(q));
        }
        return Promise.resolve({ status: 200, data: [] });
    });
});

afterEach(() => {
    jest.useRealTimers();
    answer = (q) => ({ status: 200, data: { q, engine: "trie", suggestions: ["laptop", "lamp", "laptop stand"] } });
});

const Where = () => {
    const { pathname, search } = useLocation();
    return <output data-testid="where">{pathname + search}</output>;
};

const renderAt = (url) =>
    render(withI18n(
        <MemoryRouter initialEntries={[url]}>
            <Routes>
                <Route path="*" element={<><Search /><Where /></>} />
            </Routes>
        </MemoryRouter>,
    ));

const box = () => screen.getByRole("searchbox");
const options = () => within(screen.getByRole("listbox")).getAllByRole("option");
const where = () => screen.getByTestId("where").textContent;

/** 디바운스를 지나 응답까지. [JA] デバウンスを過ぎて応答まで */
const settle = async () => {
    await act(async () => {
        jest.advanceTimersByTime(SUGGEST_DEBOUNCE_MS);
        await Promise.resolve();
        await Promise.resolve();
    });
};

describe("헤더 검색창 — 검색어 제안(docs/105 §8)", () => {
    it("🔴 입력이 멈춘 뒤 한 번만 묻는다 — 빠르게 친 앞 글자들의 요청은 보내지 않고, 보낸 것은 끊는다", async () => {
        renderAt("/");
        fireEvent.change(box(), { target: { value: "l" } });
        fireEvent.change(box(), { target: { value: "la" } });
        await settle();

        expect(suggestCalls()).toHaveLength(1);
        expect(suggestCalls()[0][0]).toBe("/autocomplete-service/api/suggest?q=la&limit=8");
        expect(options().map((o) => o.textContent)).toEqual(["laptop", "lamp", "laptop stand"]);

        // 다음 입력은 앞 요청의 신호를 끊는다(늦게 온 옛 응답이 새 입력 위에 뜨지 않게)
        // [JA] 次の入力は前のリクエストのシグナルを切る(遅れて届いた古い応答が新しい入力の上に出ないように)
        const firstSignal = suggestCalls()[0][1].signal;
        fireEvent.change(box(), { target: { value: "lap" } });
        expect(firstSignal.aborted).toBe(true);
    });

    it("🔴 일본어 IME 조합 중에는 묻지 않고, 조합이 끝나면 묻는다", async () => {
        renderAt("/");
        fireEvent.compositionStart(box());
        fireEvent.change(box(), { target: { value: "きゃんp" } });
        await settle();
        expect(suggestCalls()).toHaveLength(0);

        fireEvent.change(box(), { target: { value: "キャンプ" } });
        fireEvent.compositionEnd(box());
        await settle();
        expect(suggestCalls()).toHaveLength(1);
        expect(suggestCalls()[0][0]).toContain(`q=${encodeURIComponent("キャンプ")}`);
    });

    it("↓ · Enter 로 고르면 그 검색어로 바로 검색한다(다른 화면 → /browse)", async () => {
        renderAt("/");
        fireEvent.change(box(), { target: { value: "la" } });
        await settle();

        fireEvent.keyDown(box(), { key: "ArrowDown" });
        fireEvent.keyDown(box(), { key: "ArrowDown" });
        expect(box()).toHaveAttribute("aria-activedescendant", "header-search-suggestions-1");
        fireEvent.keyDown(box(), { key: "Enter" });

        expect(where()).toBe("/browse?search=lamp");
        expect(box()).toHaveValue("lamp");
        expect(screen.queryByRole("listbox")).toBeNull();
    });

    it("/browse 에서 제안을 누르면 그 자리에서 search 가 바뀐다 · Esc 는 닫기만", async () => {
        renderAt("/browse?category=3");
        fireEvent.change(box(), { target: { value: "la" } });
        await settle();
        fireEvent.keyDown(box(), { key: "Escape" });
        expect(screen.queryByRole("listbox")).toBeNull();
        expect(where()).toBe("/browse?category=3");

        fireEvent.change(box(), { target: { value: "lap" } });
        await settle();
        fireEvent.mouseDown(options()[0]);
        expect(new URLSearchParams(where().split("?")[1]).get("search")).toBe("laptop");
        expect(new URLSearchParams(where().split("?")[1]).get("category")).toBe("3");
    });

    it("🔴 서비스가 죽었거나 모양이 다르면 목록 없이 검색창은 그대로 쓴다", async () => {
        answer = () => ({ status: 200, data: "<html>fallback</html>" });
        renderAt("/");
        fireEvent.change(box(), { target: { value: "la" } });
        await settle();
        expect(screen.queryByRole("listbox")).toBeNull();

        fireEvent.submit(box().closest("form"));
        expect(where()).toBe("/browse?search=la");
    });

    it("빈 입력은 묻지 않는다", async () => {
        renderAt("/");
        fireEvent.change(box(), { target: { value: "   " } });
        await settle();
        expect(suggestCalls()).toHaveLength(0);
    });
});
