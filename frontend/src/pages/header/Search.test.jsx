import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from "react-router-dom";

import Search from "pages/header/Search";
import { withI18n } from "i18n/testing";

/** 지금 주소를 그린다 — 검색창이 주소를 어떻게 바꿨는지 본다. [JA] 今のアドレスを描く — 検索欄がアドレスをどう変えたかを見る。 */
const Where = () => {
    const { pathname, search } = useLocation();
    return <output data-testid="where">{pathname + search}</output>;
};

/** 다른 필터(전체 해제 등)가 주소를 바꾸는 흉내. [JA] 他のフィルター(全解除など)がアドレスを変える真似。 */
const ClearAll = () => {
    const navigate = useNavigate();
    return <button type="button" onClick={() => navigate("/browse?category=3")}>clear-all</button>;
};

const renderAt = (url, searchElement = <Search />) =>
    render(withI18n(
        <MemoryRouter initialEntries={[url]}>
            <Routes>
                <Route path="*" element={<>{searchElement}<Where /><ClearAll /></>} />
            </Routes>
        </MemoryRouter>,
    ));

const where = () => screen.getByTestId("where").textContent;
const box = () => screen.getByRole("searchbox");
const params = () => new URLSearchParams(where().split("?")[1] ?? "");

/**
 * 헤더 검색창 — 🐛 2026-11-27 운영 녹화(휴대폰): 없는 상품을 검색하고 검색어를 지운 뒤 카테고리를 눌러도 계속 0건.
 * [JA] ヘッダーの検索欄 — 2026-11-27 本番の録画(携帯): ない商品を検索して検索語を消した後、カテゴリーを押しても 0 件のままだった。
 */
describe("헤더 검색창", () => {
    it("🔴 /browse 에서 검색어를 다 지우면 그 자리에서 주소의 search 가 빠진다(다른 필터는 그대로)", () => {
        renderAt("/browse?search=dgwxv&category=3&page=2");
        expect(box()).toHaveValue("dgwxv");

        fireEvent.change(box(), { target: { value: "" } });

        expect(params().get("search")).toBeNull();
        expect(params().get("category")).toBe("3");
        expect(params().get("page")).toBeNull();
    });

    it("🔴 휴대폰 검색창(핸들러 없음)도 /browse 에서 검색이 된다 — 예전에는 TypeError 로 아무 일도 없었다", () => {
        renderAt("/browse?category=3");

        fireEvent.change(box(), { target: { value: "guitar" } });
        fireEvent.submit(box().closest("form"));

        expect(params().get("search")).toBe("guitar");
        expect(params().get("category")).toBe("3");
    });

    it("🔴 주소가 바뀌면(전체 해제) 입력의 옛 검색어도 지워진다", () => {
        renderAt("/browse?search=dgwxv");
        expect(box()).toHaveValue("dgwxv");

        fireEvent.click(screen.getByText("clear-all"));

        expect(where()).toBe("/browse?category=3");
        expect(box()).toHaveValue("");
    });

    it("받은 핸들러가 있으면(데스크톱) 그것으로 — 지울 때 빈 값으로 부른다", () => {
        const handler = jest.fn();
        renderAt("/browse?search=abc", <Search searchHandler={handler} />);

        fireEvent.change(box(), { target: { value: "" } });

        expect(handler).toHaveBeenCalledWith("");
    });

    it("🔴 다른 화면에서는 /browse 로 — 검색어는 인코딩한다(& 가 다른 파라미터로 잘리지 않게)", () => {
        renderAt("/");

        fireEvent.change(box(), { target: { value: "R&B 기타" } });
        fireEvent.submit(box().closest("form"));

        expect(where().startsWith("/browse?")).toBe(true);
        expect(params().get("search")).toBe("R&B 기타");
        expect([...params().keys()]).toEqual(["search"]);
    });

    it("검색을 보내면 입력에서 포커스를 뺀다 — 휴대폰 키보드가 결과를 가리지 않게", () => {
        renderAt("/browse");
        box().focus();
        expect(box()).toHaveFocus();

        fireEvent.change(box(), { target: { value: "x" } });
        fireEvent.submit(box().closest("form"));

        expect(box()).not.toHaveFocus();
    });
});
