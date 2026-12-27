/**
 * JWT 페이로드에서 화면이 쓰는 사용자 객체를 만든다.
 *
 * <p><b>왜 헬퍼로 뺐나.</b> 같은 변환이 세 군데(SignInPage, TokenRefresher 의 초기 복구와
 * 401 재발급)에 복사돼 있었고, 세 곳 모두 <b>똑같이 틀려</b> 있었다:
 *
 * <pre>
 *   roles: decodedToken.roles ? decodedToken.roles.split(",") : []
 * </pre>
 *
 * 백엔드가 넣는 클레임은 {@code roles}(복수)가 아니라 <b>{@code role}(단수)</b>이고 값은
 * {@code "ROLE_USER"} / {@code "ROLE_ADMIN"} 이다(JwtUtils.java). 따라서
 * {@code decodedToken.roles} 는 언제나 undefined 였고 <b>user.roles 는 항상 빈 배열</b>이었다.
 *
 * <p>지금까지는 역할을 실제로 검사하는 코드가 없어서 아무도 눈치채지 못했다. 그런데
 * 관리자 전용 라우트 가드를 추가하는 순간 이 빈 배열 때문에 <b>진짜 관리자까지 관리자
 * 화면에서 쫓겨난다.</b> 가드를 넣기 전에 반드시 같이 고쳐야 하는 부분이다.
 *
 * <p>단수/복수, 배열/쉼표 문자열을 모두 받아들인다. 백엔드가 나중에 표기를 바꿔도 화면이
 * 조용히 권한을 잃지 않도록 하기 위해서다.
 *
 * <p>[JA] JWT ペイロードから画面が使うユーザーオブジェクトを作る。
 *
 * <b>なぜヘルパーに切り出したか。</b> 同じ変換が三か所(SignInPage、TokenRefresher の初期復元と
 * 401 再発行)にコピーされていて、三か所とも<b>同じように間違って</b>いた:
 *
 * <pre>
 *   roles: decodedToken.roles ? decodedToken.roles.split(",") : []
 * </pre>
 *
 * <p>バックエンドが入れるクレームは {@code roles}(複数形)ではなく<b>{@code role}(単数形)</b>で、値は
 * {@code "ROLE_USER"} / {@code "ROLE_ADMIN"} である(JwtUtils.java)。したがって
 * {@code decodedToken.roles} は常に undefined で、<b>user.roles は常に空の配列</b>だった。
 *
 * <p>これまではロールを実際に検査するコードがなかったので誰も気づかなかった。しかし
 * 管理者専用のルートガードを追加した瞬間、この空の配列のせいで<b>本物の管理者まで管理者
 * 画面から追い出される。</b> ガードを入れる前に必ず一緒に直すべき部分である。
 *
 * <p>単数/複数形、配列/カンマ区切り文字列をすべて受け付ける。バックエンドが後で表記を変えても画面が
 * 黙って権限を失わないようにするためである。
 */
export function toUser(decodedToken, rawToken) {
  return {
    email: decodedToken?.sub,
    userId: uidOf(rawToken) ?? (decodedToken?.uid != null ? String(decodedToken.uid) : null),
    roles: normalizeRoles(decodedToken),
    // 공개 데모 계정 — 게이트웨이가 계정 · 자격 · 리뷰 쓰기를 막는다(DemoAccessPolicy). 화면은 안내 띠만 띄운다.
    // [JA] 公開デモアカウント — ゲートウェイが書き込みを止める。画面は案内バーだけ出す。
    demo: decodedToken?.demo === true,
    // 관리자인데 2단계 인증 · 패스키로 로그인하지 않아 일반 회원 역할만 받았다(docs/141). 화면은 까닭과 할 일을 알려 준다.
    // [JA] 管理者だが 2 段階認証 · パスキーでログインしていないため一般会員の役割だけを受け取った。画面は理由とやることを知らせる。
    adminNeedsTwoFactor: decodedToken?.adminBlocked === "two_factor",
  };
}

/**
 * 토큰의 {@code uid} 클레임을 <b>문자열 그대로</b> 읽는다.
 *
 * <p>🐛 uid 는 19자리 TSID 다. {@code jwtDecode} 는 페이로드를 {@code JSON.parse} 하므로 숫자 클레임이 JS
 * {@code Number}(2^53, 약 16자리)가 되어 <b>끝자리가 뭉개진다</b> — 1234567890123456789 가 1234567890123456800 이
 * 된다. 서버가 보내는 id(채팅 발신자 등)는 문자열이라 정확하니, 둘을 비교하면 "내 메시지"가 조용히 남의 메시지가
 * 된다(docs/48 §6-⑥). 그래서 파싱하기 전의 JSON 텍스트에서 숫자를 글자로 꺼낸다. 서명은 여기서 보지 않는다 —
 * 화면 표시용이고, 신원 판정은 서버가 검증된 토큰으로 한다.
 *
 * @returns 숫자 문자열, 없거나 읽을 수 없으면 null
 *
 * <p>[JA] トークンの {@code uid} クレームを<b>文字列のまま</b>読む。
 *
 * <p>🐛 uid は 19 桁の TSID である。{@code jwtDecode} はペイロードを {@code JSON.parse} するので、数値クレームが JS の
 * {@code Number}(2^53、約 16 桁)になって<b>末尾の桁が潰れる</b> — 1234567890123456789 が 1234567890123456800 に
 * なる。サーバーが送る id(チャットの送信者など)は文字列で正確なので、両者を比べると「自分のメッセージ」が黙って他人のメッセージに
 * なる(docs/48 §6-⑥)。そこでパース前の JSON テキストから数値を文字として取り出す。署名はここでは見ない —
 * 画面表示用であり、身元の判定はサーバーが検証済みトークンで行う。
 *
 */
export function uidOf(rawToken) {
  if (typeof rawToken !== "string") return null;
  const part = rawToken.split(".")[1];
  if (!part) return null;
  try {
    const b64 = part.replace(/-/g, "+").replace(/_/g, "/");
    const json = decodeURIComponent(
      Array.from(atob(b64.padEnd(b64.length + ((4 - (b64.length % 4)) % 4), "=")))
        .map((c) => "%" + c.charCodeAt(0).toString(16).padStart(2, "0"))
        .join("")
    );
    const m = json.match(/"uid"\s*:\s*"?(-?\d+)"?/);
    return m ? m[1] : null;
  } catch (e) {
    return null;
  }
}

/** 두 사용자 id 가 같은가 — 둘 다 있을 때만. 숫자·문자열이 섞여 와도 글자로 비교한다(정밀도 손실 없이). */
// [JA] 二つのユーザー id が同じか — 両方あるときだけ。数値・文字列が混ざって来ても文字として比較する(精度を失わずに)。
export function sameUserId(a, b) {
  return a != null && b != null && String(a) === String(b);
}

export function normalizeRoles(decodedToken) {
  const raw = decodedToken?.role ?? decodedToken?.roles;
  if (!raw) return [];

  const list = Array.isArray(raw) ? raw : String(raw).split(",");
  return list.map((r) => String(r).trim()).filter(Boolean);
}

/**
 * 관리자인가.
 *
 * <p>{@code ADMIN} 과 {@code ROLE_ADMIN} 을 모두 받는다. Spring Security 관례는 접두사가
 * 붙은 쪽이지만 코드베이스 안에 둘 다 쓰이는 곳이 있다. 한쪽만 보면 관리자가 조용히 자기
 * 화면에서 쫓겨나고, 화면에는 이유가 전혀 드러나지 않는다.
 *
 * <p>[JA] 管理者か。
 *
 * <p>{@code ADMIN} と {@code ROLE_ADMIN} の両方を受け付ける。Spring Security の慣例は接頭辞が
 * 付いた方だが、コードベース内には両方を使う箇所がある。片方だけ見ると管理者が黙って自分の
 * 画面から追い出され、画面には理由がまったく現れない。
 */
export function isAdmin(user) {
  return normalizeRolesFromUser(user).some(
    (role) => role === "ADMIN" || role === "ROLE_ADMIN"
  );
}

function normalizeRolesFromUser(user) {
  const roles = user?.roles;
  if (!Array.isArray(roles)) return [];
  return roles.map((r) => String(r).trim().toUpperCase());
}
