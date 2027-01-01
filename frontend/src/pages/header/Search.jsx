import { MagnifyingGlassIcon } from "@heroicons/react/24/outline";
import { useEffect, useRef, useState } from "react";
import { useSearchParams, useLocation, useNavigate } from "react-router-dom";
import { useTranslation } from "i18n/I18nProvider";
import { getRequest } from "util/api";

/**
 * 헤더 검색창.
 *
 * <p>🐛 2026-11-27 운영 녹화(휴대폰): 없는 상품을 검색해 0건 → 검색창 글자를 지우고 카테고리를 눌러도 계속 0건.
 * 세 가지가 겹쳤다.
 * <ol>
 *   <li>글자를 지워도 주소의 {@code search} 는 그대로였다 — 지운 뒤 검색 버튼을 다시 눌러야만 빠졌다. 그래서 카테고리를
 *       누르면 그 옛 검색어가 같이 걸려 0건.</li>
 *   <li>휴대폰 검색창({@code <Search />})은 {@code searchHandler} 를 받지 않는데 /browse 에서 그것을 불렀다 —
 *       {@code TypeError} 로 검색 버튼이 아무 일도 하지 않았다. 이제 받지 못하면 주소를 직접 고친다.</li>
 *   <li>입력이 {@code defaultValue} 라 주소가 바뀌어도(전체 해제 · 다른 화면에서 온 검색) 옛 글자가 남았다.</li>
 * </ol>
 * 검색을 보내면 입력에서 포커스를 빼 휴대폰 키보드가 결과를 가리지 않게 한다. 다른 화면에서 /browse 로 갈 때 검색어는
 * 인코딩한다({@code &} · {@code #} 가 다른 파라미터로 잘리지 않게).
 *
 * <p>[JA] 🐛 2026-11-27 本番の録画(スマホ): 存在しない商品を検索 → 検索欄の文字を消してカテゴリを押しても 0 件のまま。
 *      ① 文字を消してもアドレスの search が残った ② スマホの検索欄は searchHandler を受け取らないのに /browse で呼んで TypeError
 *      ③ 入力が defaultValue でアドレスが変わっても古い文字が残った。今は消した時点で search を外し、ハンドラがなければ
 *      アドレスを直接直し、入力はアドレスに合わせる。送信後はフォーカスを外してキーボードを閉じる。
 */
/**
 * 검색창 앞의 카테고리 목록 — 옆 메뉴(MenuSidebar)와 같은 API. 🐛 2026-11-28 까지는 고정 샘플 넷(Computers · Arts & Crafts ·
 * Baby · Book)이었고 고른 값을 어디에도 쓰지 않았다. 처음 쓰려 할 때(마우스를 올림 · 포커스) 한 번 받고 페이지가 살아 있는 동안
 * 재사용한다 — 첫 화면 로딩에 요청을 얹지 않는다. 못 받으면 '전체' 만 남는다(검색은 그대로 된다).
 * [JA] 検索欄の前のカテゴリー一覧 — 横メニューと同じ API。以前は固定サンプル四つで、選んだ値をどこにも使っていなかった。
 *      最初に使おうとしたとき(ホバー · フォーカス)に一回だけ受け、ページの間は使い回す。受けられなければ「すべて」だけ。
 */
let categoriesPromise = null;
export function loadSearchCategories() {
    if (!categoriesPromise) {
        categoriesPromise = Promise.resolve()
            .then(() => getRequest("/catalog-service/api/category/categories"))
            .then((res) => (Array.isArray(res?.data) ? res.data.filter((c) => c && c.id != null && c.name) : []))
            .catch(() => {
                categoriesPromise = null; // 다음에 다시 시도 [JA] 次にまた試す
                return [];
            });
    }
    return categoriesPromise;
}

/** 시험용 [JA] 試験用 */
export function resetSearchCategoriesForTest() {
    categoriesPromise = null;
}

/**
 * 검색어 제안(docs/105 §8 · §14) — autocomplete-service. 응답이 모양이 다르면(옛 게이트웨이 · 오류) 빈 목록 — 검색창은 그대로 쓴다.
 * 디바운스 뒤 한 번, 앞 요청은 AbortController 로 끊는다(끊지 않으면 늦게 온 옛 응답이 새 입력 위에 뜬다).
 * [JA] 検索語の提案 — 形が違えば空の一覧。デバウンスの後に一回、前の要求は AbortController で切る。
 */
export const SUGGEST_DEBOUNCE_MS = 200;
export function fetchSuggestions(q, signal) {
    return getRequest(`/autocomplete-service/api/suggest?q=${encodeURIComponent(q)}&limit=8`, { signal })
        .then((res) => (Array.isArray(res?.data?.suggestions) ? res.data.suggestions.filter((t) => typeof t === "string") : []))
        .catch(() => []);
}

const Search = ({ searchHandler }) => {
    const { t } = useTranslation();

    const [searchParams, setSearchParams] = useSearchParams();
    const { pathname } = useLocation();
    const navigate = useNavigate();
    const urlSearch = searchParams.get("search") || "";
    const [query, setQuery] = useState(urlSearch);
    // 검색어 제안 — 목록 · 열림 · 키보드로 고른 자리 · IME 조합 중인가
    // [JA] 検索語の提案 — 一覧 · 開閉 · キーボードで選んだ位置 · IME の変換中か
    const [suggestions, setSuggestions] = useState([]);
    const [open, setOpen] = useState(false);
    const [active, setActive] = useState(-1);
    const composing = useRef(false);
    const timer = useRef(null);
    const inflight = useRef(null);
    const listId = "header-search-suggestions";

    const cancelSuggest = () => {
        clearTimeout(timer.current);
        inflight.current?.abort();
        inflight.current = null;
    };
    useEffect(() => cancelSuggest, []);

    /** 입력이 멈추면 한 번 묻는다. 조합 중(일본어 IME)에는 묻지 않는다 — 변환 전 글자로는 맞는 것이 없다(docs/105 §8). */
    // [JA] 入力が止まったら一回尋ねる。変換中は尋ねない
    const requestSuggestions = (value) => {
        cancelSuggest();
        const q = value.trim();
        if (!q || composing.current) {
            setSuggestions([]);
            setOpen(false);
            return;
        }
        timer.current = setTimeout(() => {
            const ctrl = new AbortController();
            inflight.current = ctrl;
            fetchSuggestions(q, ctrl.signal).then((list) => {
                if (ctrl.signal.aborted) return;
                setSuggestions(list);
                setActive(-1);
                setOpen(list.length > 0);
            });
        }, SUGGEST_DEBOUNCE_MS);
    };

    // 주소의 검색어가 바뀌면(전체 해제 · 다른 검색창 · 뒤로 가기) 입력도 따라간다
    // [JA] アドレスの検索語が変われば入力も合わせる
    useEffect(() => {
        setQuery(urlSearch);
    }, [urlSearch]);

    const onBrowse = pathname === "/browse";
    const [categories, setCategories] = useState([]);
    // /browse 밖에서 고른 카테고리 — 검색하면 주소에 싣는다. /browse 에서는 주소의 category 가 곧 선택이다.
    // [JA] /browse の外で選んだカテゴリー — 検索するとアドレスに載せる。/browse ではアドレスの category が選択そのもの
    const [pickedCategory, setPickedCategory] = useState("");
    const urlCategory = searchParams.get("category") || "";
    const selectedCategory = onBrowse ? urlCategory : pickedCategory;

    const wantCategories = () => {
        if (categories.length > 0) return;
        loadSearchCategories().then((list) => setCategories(list));
    };

    // 주소의 카테고리가 목록에 없으면(목록을 아직 안 받음 등) 그 값 하나만이라도 보이게 받아 둔다
    // [JA] アドレスのカテゴリーが一覧になければ(まだ受けていない等)受けておく
    useEffect(() => {
        if (onBrowse && urlCategory && categories.length === 0) {
            let alive = true;
            loadSearchCategories().then((list) => alive && setCategories(list));
            return () => { alive = false; };
        }
        return undefined;
    }, [onBrowse, urlCategory, categories.length]);

    /** 카테고리를 바꾼다 — /browse 면 그 자리에서(하위 카테고리 · 쪽은 뺀다, 검색어는 그대로), 밖이면 다음 검색에 싣는다. */
    // [JA] カテゴリーを変える — /browse ならその場で(下位カテゴリー · ページは外す、検索語はそのまま)、外なら次の検索に載せる
    const handleCategory = (e) => {
        const value = e.target.value;
        if (!onBrowse) {
            setPickedCategory(value);
            return;
        }
        const next = new URLSearchParams(searchParams);
        if (value) {
            next.set("category", value);
        } else {
            next.delete("category");
        }
        next.delete("subCategory");
        next.delete("page");
        setSearchParams(next);
    };

    /** /browse 의 검색어를 바꾼다 — 받은 핸들러가 있으면 그것으로(다른 필터 규칙과 같게), 없으면 주소를 직접. */
    // [JA] /browse の検索語を変える — ハンドラがあればそれで、なければアドレスを直接
    const applySearch = (value) => {
        if (typeof searchHandler === "function") {
            searchHandler(value);
            return;
        }
        const next = new URLSearchParams(searchParams);
        if (value) {
            next.set("search", value);
        } else {
            next.delete("search");
        }
        next.delete("exact");
        next.delete("page");
        setSearchParams(next);
    };

    const handleChange = (e) => {
        const value = e.target.value;
        setQuery(value);
        requestSuggestions(value);
        // 다 지우면 그 자리에서 검색 조건도 뺀다 — 지운 뒤 카테고리를 눌러도 옛 검색어가 남지 않게
        // [JA] 全部消したらその場で検索条件も外す
        if (value === "" && onBrowse && urlSearch !== "") {
            applySearch("");
        }
    };

    const runSearch = (value) => {
        cancelSuggest();
        setOpen(false);
        if (onBrowse) {
            applySearch(value);
        } else if (value.length >= 1 || pickedCategory) {
            const next = new URLSearchParams();
            if (value) next.set("search", value);
            if (pickedCategory) next.set("category", pickedCategory);
            navigate(`/browse?${next.toString()}`);
        }
    };

    const handleSearch = (e) => {
        e.preventDefault();
        // 휴대폰 키보드를 닫는다 — 열린 채면 결과 화면을 가린다
        // [JA] スマホのキーボードを閉じる
        e.currentTarget.querySelector("input")?.blur();
        runSearch(query.trim());
    };

    /** 제안을 고른다 — 입력을 그 검색어로 바꾸고 바로 검색한다. [JA] 提案を選ぶ — 入力をその語にしてすぐ検索 */
    const pick = (term) => {
        setQuery(term);
        runSearch(term);
    };

    const handleKeyDown = (e) => {
        if (!open || suggestions.length === 0) return;
        if (e.key === "ArrowDown") {
            e.preventDefault();
            setActive((i) => (i + 1) % suggestions.length);
        } else if (e.key === "ArrowUp") {
            e.preventDefault();
            setActive((i) => (i <= 0 ? suggestions.length - 1 : i - 1));
        } else if (e.key === "Enter" && active >= 0 && !composing.current) {
            e.preventDefault();
            pick(suggestions[active]);
        } else if (e.key === "Escape") {
            setOpen(false);
            setActive(-1);
        }
    };

    return (
        <div className="flex-grow relative">
        <form
            onSubmit={handleSearch}
            role="search"
            className="bg-amazon-orange flex flex-grow items-center rounded-md max-md:mx-4 max-md:mb-2"
        >
            <select
                aria-label={t("header.search.category")}
                value={selectedCategory}
                onChange={handleCategory}
                onFocus={wantCategories}
                onPointerEnter={wantCategories}
                className="hidden md:inline h-11 w-24 rounded-l text-gray-700 px-2 text-sm bg-gray-100 border-r border-gray-300 cursor-pointer outline-none"
            >
                {/* value 는 카테고리 id — 화면의 다른 카테고리 링크(/browse?category=<id>)와 같다. 이름은 서버의 이름 그대로. [JA] value はカテゴリー id — 画面の他のカテゴリーリンク(/browse?category=<id>)と同じ。名前はサーバーの名前そのまま。 */}
                <option value="">{t("header.search.all")}</option>
                {categories.map((c) => (
                    <option key={c.id} value={String(c.id)}>{c.name}</option>
                ))}
                {selectedCategory && !categories.some((c) => String(c.id) === selectedCategory) && (
                    <option value={selectedCategory}>{t("header.search.category")}</option>
                )}
            </select>
            <input
                type="search"
                enterKeyHint="search"
                className="outline-none w-full h-11 text-black pl-3 max-md:rounded-l"
                placeholder={t("header.search.placeholder")}
                onChange={handleChange}
                onKeyDown={handleKeyDown}
                onCompositionStart={() => { composing.current = true; cancelSuggest(); }}
                onCompositionEnd={(e) => { composing.current = false; requestSuggestions(e.currentTarget.value); }}
                onBlur={() => setOpen(false)}
                autoComplete="off"
                aria-autocomplete="list"
                aria-controls={listId}
                aria-activedescendant={open && active >= 0 ? `${listId}-${active}` : undefined}
                value={query}
            />
            <button type="submit">
                <MagnifyingGlassIcon className="text-amazon-blue_dark h-8 w-8 my-1 mx-2 cursor-pointer" />
            </button>
        </form>
        {open && suggestions.length > 0 && (
            <ul
                id={listId}
                role="listbox"
                aria-label={t("header.search.suggestions")}
                className="absolute z-50 left-0 right-0 md:left-24 max-md:mx-4 bg-white text-black rounded-b-md shadow-lg border border-gray-200 overflow-hidden"
            >
                {suggestions.map((term, i) => (
                    <li
                        key={term}
                        id={`${listId}-${i}`}
                        role="option"
                        aria-selected={i === active}
                        // mousedown 에서 고른다 — click 이면 그 전에 입력의 blur 가 목록을 닫는다
                        // [JA] mousedown で選ぶ — click だとその前に入力の blur が一覧を閉じる
                        onMouseDown={(e) => { e.preventDefault(); pick(term); }}
                        onMouseEnter={() => setActive(i)}
                        className={`px-3 py-2 text-sm cursor-pointer ${i === active ? "bg-gray-100" : ""}`}
                    >
                        {term}
                    </li>
                ))}
            </ul>
        )}
       </div>
    );

}

export default Search;
