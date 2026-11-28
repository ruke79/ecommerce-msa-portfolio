import { MagnifyingGlassIcon } from "@heroicons/react/24/outline";
import { useEffect, useState } from "react";
import { useSearchParams, useLocation, useNavigate } from "react-router-dom";
import { useTranslation } from "i18n/I18nProvider";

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
const Search = ({ searchHandler }) => {
    const { t } = useTranslation();

    const [searchParams, setSearchParams] = useSearchParams();
    const { pathname } = useLocation();
    const navigate = useNavigate();
    const urlSearch = searchParams.get("search") || "";
    const [query, setQuery] = useState(urlSearch);

    // 주소의 검색어가 바뀌면(전체 해제 · 다른 검색창 · 뒤로 가기) 입력도 따라간다
    // [JA] アドレスの検索語が変われば入力も合わせる
    useEffect(() => {
        setQuery(urlSearch);
    }, [urlSearch]);

    const onBrowse = pathname === "/browse";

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
        next.delete("page");
        setSearchParams(next);
    };

    const handleChange = (e) => {
        const value = e.target.value;
        setQuery(value);
        // 다 지우면 그 자리에서 검색 조건도 뺀다 — 지운 뒤 카테고리를 눌러도 옛 검색어가 남지 않게
        // [JA] 全部消したらその場で検索条件も外す
        if (value === "" && onBrowse && urlSearch !== "") {
            applySearch("");
        }
    };

    const handleSearch = (e) => {
        e.preventDefault();
        // 휴대폰 키보드를 닫는다 — 열린 채면 결과 화면을 가린다
        // [JA] スマホのキーボードを閉じる
        e.currentTarget.querySelector("input")?.blur();

        const value = query.trim();
        if (onBrowse) {
            applySearch(value);
        } else if (value.length >= 1) {
            navigate(`/browse?search=${encodeURIComponent(value)}`);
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
                defaultValue="All"
                className="hidden md:inline h-11 w-16 rounded-l text-gray-700 px-2 text-sm bg-gray-100 border-r border-gray-300 cursor-pointer outline-none"
            >
                {/* value 는 코드 값이라 그대로 두고, 보이는 이름만 번역한다. */}
                {/* [JA] value はコード値なのでそのままにし、表示名だけを翻訳する。 */}
                <option disabled value="All">
                    {t("header.search.all")}
                </option>
                <option value="Computers">{t("header.search.computers")}</option>
                <option value="Arts & Crafts">{t("header.search.arts_crafts")}</option>
                <option value="Baby">{t("header.search.baby")}</option>
                <option value="Book">{t("header.search.book")}</option>
            </select>
            <input
                type="search"
                enterKeyHint="search"
                className="outline-none w-full h-11 text-black pl-3 max-md:rounded-l"
                placeholder={t("header.search.placeholder")}
                onChange={handleChange}
                value={query}
            />
            <button type="submit">
                <MagnifyingGlassIcon className="text-amazon-blue_dark h-8 w-8 my-1 mx-2 cursor-pointer" />
            </button>
        </form>
       </div>
    );

}

export default Search;
