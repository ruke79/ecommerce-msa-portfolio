import { FLUSH_MS, MAX_EVENTS, SEARCH_LOG_URL, flushSearchLog, recordSearch, resetSearchLogForTest, searchLogSession } from "util/searchLog";

/**
 * 검색 기록 비컨 — 모아서 10초마다 · 20개면 바로 · 탭을 떠날 때, text/plain 비컨으로. 사용자 정보는 싣지 않는다.
 * [JA] 検索ログのビーコン — 集めて 10 秒ごと · 20 件なら即 · タブを離れるとき、text/plain のビーコンで。
 */
describe("searchLog", () => {
    let beacon;

    beforeEach(() => {
        jest.useFakeTimers();
        resetSearchLogForTest();
        window.sessionStorage.clear();
        beacon = jest.fn(() => true);
        Object.defineProperty(window.navigator, "sendBeacon", { value: beacon, configurable: true });
    });

    afterEach(() => {
        jest.useRealTimers();
    });

    const readBlob = (blob) => new Promise((resolve) => {
        const reader = new FileReader();
        reader.onload = () => resolve(JSON.parse(reader.result));
        reader.readAsText(blob);
    });
    const sentBodies = async () => Promise.all(beacon.mock.calls.map(([, blob]) => readBlob(blob)));

    it("🔴 모은 검색을 10초 뒤 한 통으로 — 세션 id 는 탭마다 같은 난수, 빈 검색어는 세지 않는다", async () => {
        recordSearch(" 원피스 ", 12);
        recordSearch("", 3);
        recordSearch("코트", 0);
        expect(beacon).not.toHaveBeenCalled();
        jest.advanceTimersByTime(FLUSH_MS);
        jest.useRealTimers();
        expect(beacon).toHaveBeenCalledTimes(1);
        expect(beacon.mock.calls[0][0]).toBe(SEARCH_LOG_URL);
        expect(beacon.mock.calls[0][1].type).toBe("text/plain;charset=utf-8");
        const [body] = await sentBodies();
        expect(body).toEqual({ sessionId: searchLogSession(), events: [{ q: "원피스", results: 12 }, { q: "코트", results: 0 }] });
        expect(Object.keys(body)).toEqual(["sessionId", "events"]);
    });

    it("20개가 차면 기다리지 않고 보낸다", () => {
        for (let i = 0; i < MAX_EVENTS; i++) recordSearch(`q${i}`, 1);
        expect(beacon).toHaveBeenCalledTimes(1);
    });

    it("탭을 떠나면(pagehide) 남은 것을 보낸다", () => {
        recordSearch("가방", 4);
        window.dispatchEvent(new Event("pagehide"));
        expect(beacon).toHaveBeenCalledTimes(1);
        flushSearchLog();
        expect(beacon).toHaveBeenCalledTimes(1);
    });

    it("비컨이 거절하면 fetch keepalive 로 — 쿠키 없이", () => {
        beacon.mockReturnValue(false);
        global.fetch = jest.fn(() => Promise.resolve({}));
        recordSearch("모자", 2);
        flushSearchLog();
        expect(global.fetch).toHaveBeenCalledWith(SEARCH_LOG_URL, expect.objectContaining({ method: "POST", keepalive: true, credentials: "omit" }));
        delete global.fetch;
    });
});
