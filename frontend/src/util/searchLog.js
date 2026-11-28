import { API_BASE } from "util/apiBase";

/**
 * 검색 기록 비컨(docs/103 §3 단계 0) — 결과를 받은 검색을 모아 10초마다(또는 탭을 떠날 때) 한 통으로 보낸다.
 *
 * <p>왜 화면이 보내나: 검색 1 · 2쪽은 Cloudflare 가 30초 앞단 캐시로 답해(docs/91 §2-9) 서버가 세면 자주 찾는 검색어일수록
 * 적게 센다. 이 POST 는 캐시 밖이다. 사용자 id 는 싣지 않는다 — 세션 id 는 이 탭의 난수(sessionStorage)일 뿐이고, 출처는 서버가 정한다.
 * 보내기는 `navigator.sendBeacon`(탭을 닫아도 간다) · `text/plain`(브라우저에 따라 JSON Blob 비컨을 거절한다), 없으면 `fetch` keepalive.
 * 실패해도 아무것도 하지 않는다 — 분석용이고, 광고 차단기가 막는 것도 정상이다(그래서 0건률은 'JS 를 돌리는 손님 기준').
 *
 * <p>[JA] 検索ログのビーコン — 結果を受けた検索を集め、10 秒ごと(またはタブを離れるとき)に一通で送る。画面が送るのは、検索の
 * 1 · 2 ページ目を Cloudflare が 30 秒キャッシュで返し、サーバーで数えるとよく探される語ほど少なくなるため。ユーザー id は載せない。
 */
export const SEARCH_LOG_URL = `${API_BASE}/catalog-service/api/search-log`;
export const FLUSH_MS = 10_000;
export const MAX_EVENTS = 20;
const SESSION_KEY = "search-log-session";

let buffer = [];
let timer = null;
let listening = false;
let memorySession = null;

function newSession() {
  return typeof crypto !== "undefined" && crypto.randomUUID
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
}

export function searchLogSession() {
  try {
    const saved = window.sessionStorage.getItem(SESSION_KEY);
    if (saved) return saved;
    const fresh = newSession();
    window.sessionStorage.setItem(SESSION_KEY, fresh);
    return fresh;
  } catch (e) {
    // 저장소를 못 쓴다(사생활 보호 모드) — 이 페이지 동안의 메모리로. [JA] ストレージが使えない — メモリで。
    memorySession = memorySession || newSession();
    return memorySession;
  }
}

function send(body) {
  try {
    if (typeof navigator !== "undefined" && typeof navigator.sendBeacon === "function"
        && navigator.sendBeacon(SEARCH_LOG_URL, new Blob([body], { type: "text/plain;charset=UTF-8" }))) {
      return;
    }
    if (typeof fetch === "function") {
      fetch(SEARCH_LOG_URL, { method: "POST", body, keepalive: true, credentials: "omit",
        headers: { "Content-Type": "text/plain;charset=UTF-8" } }).catch(() => {});
    }
  } catch (e) {
    // 보내지 못해도 검색에는 영향이 없다. [JA] 送れなくても検索には影響しない。
  }
}

/** 모은 검색을 지금 보낸다. [JA] 集めた検索を今送る。 */
export function flushSearchLog() {
  if (timer) {
    clearTimeout(timer);
    timer = null;
  }
  while (buffer.length > 0) {
    const events = buffer.splice(0, MAX_EVENTS);
    send(JSON.stringify({ sessionId: searchLogSession(), events }));
  }
}

function listenForLeave() {
  if (listening || typeof window === "undefined") return;
  listening = true;
  window.addEventListener("pagehide", flushSearchLog);
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "hidden") flushSearchLog();
  });
}

/**
 * 결과를 받은 검색 하나 — 검색어와 그 결과 수. 빈 검색어는 세지 않는다.
 * [JA] 結果を受けた検索一件 — 検索語とその件数。空の語は数えない。
 */
export function recordSearch(term, results) {
  const q = typeof term === "string" ? term.trim() : "";
  if (!q) return;
  buffer.push({ q: q.slice(0, 200), results: Math.max(0, Number.isFinite(results) ? Math.floor(results) : 0) });
  listenForLeave();
  if (buffer.length >= MAX_EVENTS) {
    flushSearchLog();
  } else if (!timer) {
    timer = setTimeout(flushSearchLog, FLUSH_MS);
  }
}

/** 시험용 — 모은 것과 타이머를 비운다. [JA] 試験用。 */
export function resetSearchLogForTest() {
  buffer = [];
  if (timer) clearTimeout(timer);
  timer = null;
  memorySession = null;
}
