import { fireEvent, render, screen } from "@testing-library/react";

import UnderstoodNotice from "components/browse/UnderstoodNotice";
import { withI18n } from "i18n/testing";

const FULL = { productTypes: ["Running Shoes"], colorFamilies: ["Red"], sizes: ["270"], priceMin: null, priceMax: 37 };

describe("'다음 조건으로 찾았어요' — 해석한 검색", () => {
    it("쓴 조건을 모두 보이고, 끄면 알린다", () => {
        const onExact = jest.fn();
        render(withI18n(<UnderstoodNotice understood={FULL} onExact={onExact} />));
        ["다음 조건으로 찾았어요", "Running Shoes", "빨강", "270", "37$ 이하"].forEach((s) => expect(screen.getByText(s)).toBeTruthy());
        fireEvent.click(screen.getByRole("button", { name: "검색어 그대로 찾기" }));
        expect(onExact).toHaveBeenCalledTimes(1);
    });

    it("일본어 화면 · 가격 범위 · 종류가 많으면 셋까지", () => {
        render(withI18n(<UnderstoodNotice onExact={() => {}}
            understood={{ productTypes: ["A", "B", "C", "D", "E"], priceMin: 10, priceMax: 20 }} />, "ja"));
        ["次の条件で探しました", "A · B · C ほか2種類", "10$〜20$"].forEach((s) => expect(screen.getByText(s)).toBeTruthy());
    });

    it("🔴 해석하지 않은 검색이면 아무것도 그리지 않는다", () => {
        const { container } = render(withI18n(<><UnderstoodNotice onExact={() => {}} />
            <UnderstoodNotice understood={{ productTypes: [] }} onExact={() => {}} /></>));
        expect(container.textContent).toBe("");
    });

    it("🔴 서버가 아는 색 계열은 모두 번역이 있다", () => {
        const colors = ["Red", "Blue", "Green", "Yellow", "Orange", "Purple", "Pink", "Brown", "Black", "White", "Gray"];
        for (const lang of ["ko", "ja"]) {
            const { container, unmount } = render(withI18n(
                <UnderstoodNotice understood={{ productTypes: ["A"], colorFamilies: colors }} onExact={() => {}} />, lang));
            expect(container.textContent).not.toContain("browse.understood");
            unmount();
        }
    });
});
