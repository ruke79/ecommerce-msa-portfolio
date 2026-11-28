import { compareArrays, filterArray, removeDublicates, randomize, selectableValues } from "util/array_utils";

/**
 * 🐛 회귀 대상: `randomize` 가 `array.sort(() => 0.5 - Math.random())` 이었다.
 *
 * 두 가지가 틀렸다 — 원본 배열을 제자리에서 뒤섞었고(로더가 준 데이터나 redux 상태까지
 * 순서가 바뀐다), 무작위 비교자는 정렬 알고리즘의 일관성 전제를 깨서 특정 순열이 훨씬 자주
 * 나온다. 지금은 복사본에 Fisher–Yates 를 돌린다.
 *
 * <p>[JA] 🐛 回帰対象: `randomize` が `array.sort(() => 0.5 - Math.random())` だった。
 *
 * <p>二点が間違っていた — 元の配列をインプレースでかき混ぜ(ローダーが渡したデータや redux の状態まで
 * 順序が変わる)、ランダムな比較関数はソートアルゴリズムの一貫性の前提を破って特定の順列がはるかに頻繁に
 * 出る。いまはコピーに対して Fisher–Yates を回す。
 */
describe("randomize", () => {
  it("does not mutate the caller's array", () => {
    const source = [1, 2, 3, 4, 5];
    const snapshot = [...source];

    randomize(source);

    // 이것이 핵심 회귀 검사다. sort 기반 구현에서는 실패한다.
    // [JA] これが核心の回帰検査である。sort ベースの実装では失敗する。
    expect(source).toEqual(snapshot);
  });

  it("returns a new array containing exactly the same elements", () => {
    const source = ["a", "b", "c", "d"];
    const shuffled = randomize(source);

    expect(shuffled).not.toBe(source);
    expect([...shuffled].sort()).toEqual([...source].sort());
  });

  it("handles empty and single-element arrays", () => {
    expect(randomize([])).toEqual([]);
    expect(randomize([7])).toEqual([7]);
  });

  it("reaches more than one arrangement over many runs", () => {
    // 편향 자체를 통계적으로 증명하려는 게 아니다. "사실상 안 섞인다"는 명백한 고장만
    // 잡는다 — 4원소 배열을 200번 섞었는데 순열이 하나뿐이면 그건 셔플이 아니다.
    // [JA] 偏りそのものを統計的に証明しようというのではない。「事実上混ざらない」という明白な故障だけを
    //      捕まえる — 4 要素の配列を 200 回シャッフルして順列が一つしかなければ、それはシャッフルではない。
    const seen = new Set();
    for (let i = 0; i < 200; i++) {
      seen.add(randomize([1, 2, 3, 4]).join(","));
    }
    expect(seen.size).toBeGreaterThan(1);
  });
});

describe("compareArrays", () => {
  it("is true for the same objects in a different order", () => {
    expect(compareArrays([{ a: 1 }, { b: 2 }], [{ b: 2 }, { a: 1 }])).toBe(true);
  });

  it("is false when lengths differ", () => {
    expect(compareArrays([{ a: 1 }], [{ a: 1 }, { b: 2 }])).toBe(false);
  });

  it("is false when contents differ", () => {
    expect(compareArrays([{ a: 1 }], [{ a: 2 }])).toBe(false);
  });

  it("ignores key ordering within an object", () => {
    expect(compareArrays([{ a: 1, b: 2 }], [{ b: 2, a: 1 }])).toBe(true);
  });
});

describe("filterArray", () => {
  it("collects values whose name matches", () => {
    const details = [
      { name: "Style", value: "Casual" },
      { name: "Material", value: "Cotton" },
      { name: "Style", value: "Formal" },
    ];
    expect(filterArray(details, "Style")).toEqual(["Casual", "Formal"]);
  });

  it("returns an empty array when nothing matches", () => {
    expect(filterArray([{ name: "Style", value: "Casual" }], "Color")).toEqual([]);
  });
});

describe("removeDublicates", () => {
  it("keeps only the first occurrence of each value", () => {
    expect(removeDublicates(["a", "b", "a", "c", "b"])).toEqual(["a", "b", "c"]);
  });
});

/**
 * 🐛 2026-11-26 운영: 사이즈 메뉴의 이름 없는 칸(NULL · '')을 누르면 `?size=null` 검색이 돼 0건 · 메뉴가 모두 비었다.
 * [JA] サイズメニューの名前のない欄(NULL · '')を押すと ?size=null の検索で 0 件になっていた。
 */
describe("selectableValues — 필터 메뉴에 그릴 값만", () => {
  it("null · undefined · 빈 문자열 · 공백뿐인 값을 빼고 중복을 지운다", () => {
    expect(selectableValues([null, "", "  ", undefined, "M", "M", "L"])).toEqual(["M", "L"]);
  });

  it("0 같은 값은 남긴다 — 빈 값만 뺀다", () => {
    expect(selectableValues([0, "0", "S"])).toEqual([0, "0", "S"]);
  });

  it("배열이 아니면 빈 목록", () => {
    expect(selectableValues(undefined)).toEqual([]);
    expect(selectableValues(null)).toEqual([]);
  });
});
