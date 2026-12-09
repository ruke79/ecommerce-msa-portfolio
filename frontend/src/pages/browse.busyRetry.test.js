jest.mock("util/api", () => ({ getRequest: jest.fn(), isAbortedRequest: () => false }));
const { getRequest } = require("util/api");
const { fetchBrowsePage, busyRetryDelayMs } = require("pages/browse");

const busy = (retryAfter) => Object.assign(new Error("503"), { response: { status: 503, headers: retryAfter ? { "retry-after": retryAfter } : {} } });
// 이 jest 에는 advanceTimersByTimeAsync 가 없다 — 약속을 흘린 뒤 시계를 움직이고 다시 흘린다.
// [JA] この jest には advanceTimersByTimeAsync がない — Promise を流してから時計を進め、再び流す。
const flush = async () => { for (let i = 0; i < 10; i += 1) await Promise.resolve(); };
const tick = async (ms) => { await flush(); jest.advanceTimersByTime(ms); await flush(); };
const params = () => new URLSearchParams("brand=Arbellu&color=%232e5a4e");

/**
 * 🔴 2026-12-04 운영: 필터를 고르고 검색이 끝나기 전에 다른 메뉴를 고르면 503 알림 — 검색 자리가 잠깐 찬 것. 검색 GET 은
 * 한 번 조용히 다시 보내고(두 번 다 quietBusy — 끝내 실패는 화면의 안내가 맡는다), 앞 조건의 요청은 signal 로 끊는다.
 * [JA] 🔴 2026-12-04 本番: フィルタを選び検索が終わる前に別のメニューを選ぶと 503 通知 — 検索枠が一時的に埋まったもの。検索 GET は
 *      一度静かに再送し(二回とも quietBusy — 最終的な失敗は画面の案内が担う)、前の条件の要求は signal で切る。
 */
describe("browse fetchBrowsePage — 503 한 번 다시 · 끊기", () => {
  beforeEach(() => {
    jest.useFakeTimers();
    getRequest.mockReset();
  });
  afterEach(() => jest.useRealTimers());

  it("🔴 첫 503 은 조용히(quietBusy) — Retry-After 만큼(길어도 1.5초) 기다려 한 번 더, 그 결과를 돌려준다", async () => {
    getRequest.mockRejectedValueOnce(busy("2")).mockResolvedValueOnce({ status: 200, data: { totalProducts: 1 } });
    const signal = new AbortController().signal;
    const p = fetchBrowsePage(params(), 1, signal);
    await tick(1499);
    expect(getRequest).toHaveBeenCalledTimes(1);
    await tick(1);
    await expect(p).resolves.toEqual({ totalProducts: 1 });
    expect(getRequest).toHaveBeenCalledTimes(2);
    expect(getRequest.mock.calls[0][1].quietBusy).toBe(true);
    // AbortSignal 은 toEqual 로 비교하지 않는다(다를 때 jest 가 차이를 그리다 죽는다) — 같은 객체인지만
    // [JA] AbortSignal は toEqual で比較しない(異なるとき jest が差分を描こうとして落ちる) — 同じオブジェクトかだけ
    expect(getRequest.mock.calls[0][1].signal === signal).toBe(true);
    // 두 번째도 조용히 — 끝내 실패하면 화면이 직전 목록 위에 '붐빔' 안내를 그린다(토스트 · '상품 없음' 이 아니라)
    // [JA] 二回目も静かに — 最終的に失敗すると画面が直前の一覧の上に「混雑」案内を描く(トースト · 「商品なし」ではなく)
    expect(getRequest.mock.calls[1][1].quietBusy).toBe(true);
    expect(getRequest.mock.calls[1][1].signal === signal).toBe(true);
  });

  it("두 번째도 503 이면 그 오류를 올린다(loader 가 실패 표시로) · 503 이 아닌 실패는 다시 보내지 않는다", async () => {
    getRequest.mockRejectedValueOnce(busy()).mockRejectedValueOnce(busy());
    const p = fetchBrowsePage(params(), 1);
    const settled = expect(p).rejects.toHaveProperty("response.status", 503);
    await tick(1000);
    await settled;
    expect(getRequest).toHaveBeenCalledTimes(2);

    getRequest.mockReset();
    getRequest.mockRejectedValueOnce(Object.assign(new Error("500"), { response: { status: 500 } }));
    await expect(fetchBrowsePage(params(), 1)).rejects.toHaveProperty("response.status", 500);
    expect(getRequest).toHaveBeenCalledTimes(1);
  });

  it("🔴 기다리는 사이 조건이 바뀌어 끊기면(signal) 다시 보내지 않는다", async () => {
    getRequest.mockRejectedValueOnce(busy("1"));
    const ac = new AbortController();
    let rejected = false;
    fetchBrowsePage(params(), 1, ac.signal).catch(() => { rejected = true; });
    await tick(10);
    ac.abort();
    await flush();
    // 끊기지 않으면 기다림이 끝까지 가 다시 보낸다 — 약속을 기다리지 않고 상태만 본다(멈추지 않게)
    // [JA] 切られなければ待ちが最後まで進み再送する — Promise を待たず状態だけ見る(止まらないように)
    expect(rejected).toBe(true);
    await tick(2000);
    expect(getRequest).toHaveBeenCalledTimes(1);
  });

  it("Retry-After 가 없거나 이상하면 1초", () => {
    expect(busyRetryDelayMs({ headers: {} })).toBe(1000);
    expect(busyRetryDelayMs({ headers: { "retry-after": "abc" } })).toBe(1000);
    expect(busyRetryDelayMs({ headers: { "retry-after": "60" } })).toBe(1500);
  });
});
