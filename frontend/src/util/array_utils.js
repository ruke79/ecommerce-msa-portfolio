export const compareArrays = (array1, array2) => {
    if (array1.length !== array2.length) return false;
    const newArr = (object) =>
        JSON.stringify(
            Object.keys(object)
                .sort()
                .map((key) => [key, object[key]])
        );
    // 파라미터를 재할당하지 않는다. 이름은 배열인데 값은 Set 이 되어 있으면 나중에 이
    // 함수를 고치는 사람이 반드시 헷갈린다.
    // [JA] パラメータを再代入しない。名前は配列なのに値が Set になっていると、後でこの
    //      関数を直す人が必ず混乱する。
    const seen = new Set(array1.map(newArr));

    return array2.every((object) => seen.has(newArr(object)));
};

export const filterArray = (array, property) => {
    return array.filter((item) => item.name === property).map((s) => s.value);
};

export const removeDublicates = (array) => {
    return [...new Set(array)];
}

/**
 * 배열을 무작위로 섞는다.
 *
 * <p>예전 구현은 `array.sort(() => 0.5 - Math.random())` 이었다. 두 가지가 문제다.
 *
 * <p><b>1. 호출자의 배열을 망가뜨린다.</b> `Array.prototype.sort` 는 제자리 정렬이라 인자로
 * 받은 배열 자체가 바뀐다. 화면에 뿌릴 목록을 섞으려고 불렀는데 원본(로더가 준 데이터,
 * redux 상태)까지 순서가 바뀐다.
 *
 * <p><b>2. 고르게 섞이지 않는다.</b> 비교 함수는 일관성이 있어야 한다 — 같은 두 원소를
 * 비교하면 항상 같은 답이 나와야 한다. 무작위 비교자는 그 규칙을 깨서, 엔진의 정렬
 * 알고리즘이 어떤 순서를 다른 순서보다 훨씬 자주 만들어 낸다. 편향 없는 셔플은
 * Fisher–Yates 다.
 *
 * <p>[JA] 配列をランダムに並べ替える。
 *
 * <p>以前の実装は `array.sort(() => 0.5 - Math.random())` だった。問題が二つある。
 *
 * <b>1. 呼び出し側の配列を壊す。</b> `Array.prototype.sort` はインプレースのソートなので、引数として
 * 受け取った配列そのものが変わる。画面に出す一覧をシャッフルしようと呼んだのに、元データ(ローダーが渡したデータ、
 * redux の状態)まで順序が変わる。
 *
 * <b>2. 均等に混ざらない。</b> 比較関数は一貫していなければならない — 同じ二つの要素を
 * 比較すれば常に同じ答えが出なければならない。ランダムな比較関数はその規則を破り、エンジンのソート
 * アルゴリズムがある順序を他の順序よりはるかに頻繁に作り出す。偏りのないシャッフルは
 * Fisher–Yates である。
 */
export const randomize = (array) => {
    const copy = [...array];
    for (let i = copy.length - 1; i > 0; i--) {
        const j = Math.floor(Math.random() * (i + 1));
        [copy[i], copy[j]] = [copy[j], copy[i]];
    }
    return copy;
}
/**
 * 필터 메뉴에 그릴 수 있는 값만 — null · undefined · 빈 문자열 · 공백뿐인 값을 빼고 중복을 지운다.
 *
 * <p>🐛 2026-11-26 운영: 사이즈 메뉴 첫 칸이 <b>이름 없는 체크박스</b>였다. 사이즈가 하나뿐인 상품의 사이즈는
 * NULL 또는 `''` 이고(데모 생성기 · 예전 데이터), 서버의 메뉴 질의(DISTINCT)가 그 값을 그대로 내려 줬다. 그 칸을 누르면
 * `toggleInMultiValue(…, null)` 이 문자열 `"null"` 을 만들어 `?size=null` 로 검색했고 — 맞는 상품 0, 카테고리 없이 상품 전체를
 * 훑어 늦거나 503("商品を読み込めませんでした") · 메뉴까지 모두 비었다. 서버도 메뉴에서 빈 값을 뺀다(FacetQueries) — 이것은
 * 이미 캐시에 든 옛 메뉴(24시간)와 다른 응답 모양을 위한 화면 쪽 안전망이다.
 *
 * <p>[JA] フィルターメニューに描ける値だけ — null · 空文字 · 空白だけの値を外し重複を消す。サイズの空欄チェックボックスを押すと
 * `?size=null` で検索され、0 件 · メニューが全部消えていた(2026-11-26 本番)。
 */
export const selectableValues = (array) => {
    if (!Array.isArray(array)) return [];
    return [...new Set(array.filter((v) => v !== null && v !== undefined && String(v).trim() !== ""))];
};
