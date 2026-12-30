import { countries } from "components/checkout/countries";

/**
 * 나라 — 저장은 코드(ISO 3166-1 alpha-2), 화면은 지금 언어의 이름 (docs/60 §11).
 *
 * <p>예전에는 주소 폼이 영어 이름("Korea, Republic of")을 <b>값으로</b> 저장했다. 그래서 일본어 화면에서도 목록·주소
 * 카드·주문 상세가 영어였고, 번역하면 저장값이 언어마다 달라진다. 이제 코드를 저장하고 이름은 그릴 때 만든다 —
 * 이름표는 브라우저의 {@code Intl.DisplayNames}(CLDR)가 가지고 있어 250개를 사전에 옮겨 적지 않는다.
 *
 * <p>이미 저장된 주소는 영어 이름이다. 그래서 두 모양을 모두 읽는다({@link toCountryCode}). 서버(delivery-service
 * {@code CountryCodes})도 이름·코드를 모두 alpha-2 로 바꾸므로, 섞여 있어도 배송은 같다.
 *
 * <p>[JA] 国 — 保存はコード(ISO 3166-1 alpha-2)、画面は現在の言語の名前(docs/60 §11)。
 *
 * <p>以前は住所フォームが英語名("Korea, Republic of")を<b>値として</b>保存していた。そのため日本語画面でも一覧・住所
 * カード・注文詳細が英語で、翻訳すると保存値が言語ごとに変わってしまう。いまはコードを保存し、名前は描くときに作る —
 * 名前表はブラウザの {@code Intl.DisplayNames}(CLDR)が持っているので、250 個を辞書に書き写さない。
 *
 * <p>すでに保存された住所は英語名である。そのため二つの形を両方読む({@link toCountryCode})。サーバー(delivery-service
 * {@code CountryCodes})も名前・コードをすべて alpha-2 に変えるので、混ざっていても配送は同じである。
 */

const norm = (s) => String(s ?? "")
    .normalize("NFKD")
    .replace(/[̀-ͯ]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9]/g, "");

const BY_CODE = new Map(countries.map((c) => [c.code, c]));
const BY_NAME = new Map(countries.map((c) => [norm(c.name), c.code]));

/** 발송국 — 주소 폼의 기본값. */
// [JA] 発送国 — 住所フォームの既定値。
export const DEFAULT_COUNTRY = "KR";

/**
 * 배송하지 않는 나라 — 선택지에서만 뺀다. 이미 저장된 주소 · 주문은 이름을 그대로 보여야 하므로 읽기(toCountryCode ·
 * countryName)는 그대로다. 북한: 우편 · 택배를 보낼 길이 없고, 영어 목록에서 "Korea, Republic of" 바로 위라 잘못 고르기
 * 쉬웠다.
 * [JA] 配送しない国 — 選択肢からだけ外す。保存済みの住所 · 注文は名前をそのまま見せるため、読み取りは変えない。
 */
const UNDELIVERABLE = new Set(["KP"]);

/** 배송할 수 있는 나라인가 — 저장값(코드 · 옛 영어 이름) 어느 쪽이든. [JA] 配送できる国か — コードでも旧英語名でも。 */
export const isDeliverable = (value) => !UNDELIVERABLE.has(toCountryCode(value));

/** 저장값(코드 또는 옛 영어 이름) → 코드. 모르면 null. */
// [JA] 保存値(コードまたは古い英語名) → コード。わからなければ null。
export function toCountryCode(value) {
    if (!value) return null;
    const upper = String(value).trim().toUpperCase();
    if (BY_CODE.has(upper)) return upper;
    return BY_NAME.get(norm(value)) ?? null;
}

const displayNames = new Map();

function regionNames(lang) {
    if (!displayNames.has(lang)) {
        let names = null;
        try {
            names = typeof Intl !== "undefined" && Intl.DisplayNames
                ? new Intl.DisplayNames([lang], { type: "region", fallback: "none" })
                : null;
        } catch {
            names = null;
        }
        displayNames.set(lang, names);
    }
    return displayNames.get(lang);
}

/**
 * 저장값 → 화면 이름. 코드로 읽히면 그 언어의 이름(없으면 목록의 영어 이름), 못 읽으면 저장값 그대로 —
 * 사람이 직접 쓴 값일 수 있다.
 *
 * <p>[JA] 保存値 → 画面の名前。コードとして読めればその言語の名前(なければ一覧の英語名)、読めなければ保存値のまま —
 * 人が直接書いた値かもしれない。
 */
export function countryName(value, lang) {
    const code = toCountryCode(value);
    if (!code) return value ?? "";
    let name;
    try {
        name = regionNames(lang)?.of(code);
    } catch {
        name = undefined;
    }
    return name && name !== code ? name : BY_CODE.get(code).name;
}

const optionCache = new Map();

/** 주소 폼의 선택지 — {code, name}, 그 언어의 이름 순서로(일본어면 五十音順). */
// [JA] 住所フォームの選択肢 — {code, name}、その言語の名前順で(日本語なら五十音順)。
export function countryOptions(lang) {
    if (!optionCache.has(lang)) {
        const collator = new Intl.Collator(lang);
        optionCache.set(lang, countries
            .filter((c) => !UNDELIVERABLE.has(c.code))
            .map((c) => ({ code: c.code, name: countryName(c.code, lang) }))
            .sort((a, b) => collator.compare(a.name, b.name)));
    }
    return optionCache.get(lang);
}
