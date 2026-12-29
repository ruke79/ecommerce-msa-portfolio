// toBeInTheDocument, toBeDisabled 같은 DOM 전용 매처를 등록한다.
// [JA] toBeInTheDocument、toBeDisabled のような DOM 専用マッチャーを登録する。
import "@testing-library/jest-dom";
import { TextDecoder, TextEncoder } from "util";

// react-router 7 이 불러올 때 TextEncoder 를 쓴다 — 브라우저에는 있고 jsdom 16 에는 없다.
// [JA] react-router 7 は読み込み時に TextEncoder を使う — ブラウザーにはあり、jsdom 16 にはない。
global.TextEncoder ??= TextEncoder;
global.TextDecoder ??= TextDecoder;

// 테스트가 조용히 통과하지 않도록, 처리되지 않은 프라미스 거부를 드러낸다.
// [JA] テストが黙って通らないよう、処理されないプロミスの拒否を表に出す。
process.on("unhandledRejection", (reason) => {
  throw reason;
});

/**
 * @testing-library/react 13.4 는 react-dom/test-utils 의 act 를 쓰는데, React 18.3 이 그걸
 * deprecated 로 경고한다. 우리 코드의 문제가 아니고 렌더마다 스택 트레이스가 찍혀서, 진짜
 * 오류가 그 사이에 묻힌다.
 *
 * ⚠️ **이 한 가지 메시지만** 막는다. console.error 를 통째로 죽이면 PropTypes 경고나
 * "Cannot update state on unmounted component" 같은 진짜 신호까지 사라진다 — 그건 테스트를
 * 조용하게 만드는 대신 쓸모없게 만드는 짓이다.
 *
 * [JA] @testing-library/react 13.4 は react-dom/test-utils の act を使うが、React 18.3 がそれを
 * deprecated として警告する。我々のコードの問題ではなく、レンダーごとにスタックトレースが出て、本当の
 * エラーがその間に埋もれる。
 *
 * <p>⚠️ **この一つのメッセージだけ** を抑える。console.error をまるごと殺すと PropTypes の警告や
 * "Cannot update state on unmounted component" のような本物のシグナルまで消える — それはテストを
 * 静かにする代わりに役に立たなくする行為である。
 */
const originalError = console.error;
const originalWarn = console.warn;

const SILENCED = [
  // RTL 13.4 + React 18.3 조합에서 렌더마다 나온다. 우리 코드와 무관하다.
  // [JA] RTL 13.4 + React 18.3 の組み合わせでレンダーごとに出る。我々のコードとは無関係。
  "ReactDOMTestUtils.act` is deprecated",
];

const isSilenced = (args) =>
  typeof args[0] === "string" && SILENCED.some((needle) => args[0].includes(needle));

console.error = (...args) => {
  if (isSilenced(args)) return;
  originalError(...args);
};

console.warn = (...args) => {
  if (isSilenced(args)) return;
  originalWarn(...args);
};
