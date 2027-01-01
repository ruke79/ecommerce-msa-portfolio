import { useTranslation } from "i18n/I18nProvider";

const MAX_TYPES = 3;

/**
 * '다음 조건으로 찾았어요' — 이름으로는 0건이라 서버가 검색어를 해석해 다시 찾았을 때만(docs/103 단계 1). 손님이 해석을 보고 끌 수 있다.
 * 상품 종류는 카탈로그의 영어 이름 그대로다(상품 이름에 있는 말).
 *
 * [JA] 「次の条件で探しました」 — 名前では 0 件で、サーバーが検索語を解釈して探し直したときだけ。客は解釈を見て切れる。
 */
export default function UnderstoodNotice({ understood, onExact }) {
    const { t } = useTranslation();
    const types = understood?.productTypes ?? [];
    if (types.length === 0) return null;

    const { priceMin: min, priceMax: max } = understood;
    const hasMin = min !== null && min !== undefined;
    const hasMax = max !== null && max !== undefined;
    const conditions = [
        types.slice(0, MAX_TYPES).join(" · ")
            + (types.length > MAX_TYPES ? " " + t("browse.understood.more", { count: types.length - MAX_TYPES }) : ""),
        ...(understood.colorFamilies ?? []).map((c) => t(`browse.understood.color.${c.toLowerCase()}`)),
        ...(understood.sizes ?? []),
        hasMin && hasMax ? t("browse.understood.price_between", { min, max })
            : hasMin ? t("browse.understood.price_over", { min })
                : hasMax ? t("browse.understood.price_under", { max }) : null,
    ].filter(Boolean);

    return (
        <div role="status" data-testid="browse-understood"
            className="mt-4 w-full flex flex-wrap items-center gap-2 rounded border border-slate-200 bg-slate-50 px-4 py-2 text-sm text-slate-700">
            <span>{t("browse.understood.title")}</span>
            {conditions.map((c) => (
                <span key={c} className="rounded-full bg-white border border-slate-300 px-3 py-0.5">{c}</span>
            ))}
            <button type="button" onClick={onExact} className="underline text-slate-600 hover:text-slate-900">
                {t("browse.understood.exact")}
            </button>
        </div>
    );
}
