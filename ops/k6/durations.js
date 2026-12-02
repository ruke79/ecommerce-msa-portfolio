// k6 のステージ長の計算 — k6 モジュールを使わない純粋関数(LoadK6ScriptTest が node で動かす)。

/** ステージ長の合計(秒) — "1m" · "30s" · "1m30s" · "500ms"。 */
export function totalSeconds(list) {
  let sec = 0;
  for (const st of list) {
    const re = /(\d+)(ms|s|m|h)/g;
    let m;
    while ((m = re.exec(st.duration)) !== null) {
      sec += Number(m[1]) * { ms: 0.001, s: 1, m: 60, h: 3600 }[m[2]];
    }
  }
  return Math.max(1, Math.round(sec));
}
