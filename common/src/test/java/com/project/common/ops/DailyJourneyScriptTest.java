package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 매일 합성 고객 여정의 실행기(ops/80-daily-journey.sh · ops/tools/journey_plan.py · ops/k6/journey*.js — docs/133 P2).
 * [JA] 毎日の合成顧客の旅の実行器(ops/80 · 計画ツール · k6 シナリオ)。
 *
 * 지키는 것: 같은 시드면 같은 계획 · 범위를 넘는 수가 없다 · 상태에 맞춰 줄인다 · 거절돼야 할 단계가 받아들여지면 실패 ·
 * 계획에 있는데 결과가 없는 단계는 실패 · 스위치 · 열쇠가 없으면 건너뜀 · 열쇠 값은 Job 명세에도 로그에도 없다.
 * [JA] 守ること: 同じシードなら同じ計画 · 範囲外の数が無い · 状態に合わせて減らす · 拒否されるべき段階が受理されたら失敗 ·
 * 計画にあるのに結果が無い段階は失敗 · スイッチ · 鍵が無ければスキップ · 鍵の値は Job 仕様にもログにも無い。
 */
class DailyJourneyScriptTest {

    @TempDir
    Path tmp;

    private Path journey;
    private Path textfile;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/env")) && has("python3");
    }

    private static boolean has(String tool) {
        try {
            return new ProcessBuilder(tool, "--version").redirectErrorStream(true).start().waitFor(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }

    private void exe(Path file, String body) throws IOException {
        Files.writeString(file, "#!/bin/bash\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private record Run(int code, String out) {}

    private Run exec(Map<String, String> env, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /**
     * 계획 도구를 모듈(jp)로 불러 파이썬 한 토막을 돌린다 — 출력을 돌려준다.
     * [JA] 計画ツールをモジュール(jp)として読み込み、Python の断片を回す — 出力を返す。
     */
    private String py(String body) throws Exception {
        Path script = tmp.resolve("check.py");
        Files.writeString(script, """
                import importlib.util, json, sys
                spec = importlib.util.spec_from_file_location("jp", sys.argv[1])
                jp = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(jp)
                SALT = "0123456789abcdef-salt"
                def acct(n, created, withdrawn=None):
                    return {"email": "old-%02d@synthetic.invalid" % n, "created": created, "withdrawn": withdrawn}
                def order(oid, n, ending, stage, created="2026-12-01", **more):
                    return dict({"orderId": oid, "email": "old-%02d@synthetic.invalid" % n, "ending": ending, "stage": stage,
                                 "product": 0, "created": created, "rejected": False, "reviewed": False}, **more)
                """.stripIndent() + body.stripIndent(), StandardCharsets.UTF_8);
        Run r = exec(Map.of(), List.of("python3", "-I", script.toString(), repoRoot().resolve("ops/tools/journey_plan.py").toString()));
        assertThat(r.code()).as(r.out()).isZero();
        return r.out().trim();
    }

    /**
     * ops/k6/journey-plan.js 를 node 로(ESM).
     * [JA] ops/k6/journey-plan.js を node で(ESM)。
     */
    private String node(String body) throws Exception {
        Files.copy(repoRoot().resolve("ops/k6/journey-plan.js"), tmp.resolve("jplan.mjs"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Path script = tmp.resolve("check.mjs");
        Files.writeString(script, "import * as s from './jplan.mjs';\n" + body, StandardCharsets.UTF_8);
        Run r = exec(Map.of(), List.of("node", script.toString()));
        assertThat(r.code()).as(r.out()).isZero();
        return r.out().trim();
    }

    @BeforeEach
    void fakes() throws IOException {
        journey = tmp.resolve("journey");
        textfile = Files.createDirectories(tmp.resolve("textfile"));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        exe(bin.resolve("kubectl"), """
                echo "kubectl $*" >> "$FAKE/kubectl.log"
                case "$*" in
                  *"apply -f -"*) cat > "$FAKE/applied.yaml" ;;
                  *"create configmap"*) ;;
                  *"jsonpath={.data.APP_PUBLIC_URL}"*) printf '%s' "${FAKE_URL-https://shop.lab}" ;;
                  *"jsonpath={.data.SYNTHETIC_JOURNEY_ENABLED}"*) printf '%s' "${FAKE_SWITCH-true}" ;;
                  *"jsonpath={.data.SYNTHETIC_JOURNEY_KEY}"*) head -c "${FAKE_KEY_LEN-40}" /dev/zero | tr '\\0' 'k' | base64 -w0 ;;
                  *"get configmap hpa-trial"*) exit 1 ;;
                  *"get deploy -o jsonpath"*) printf '%b' "catalog-service|3|3|1|1|1\\ngateway-server|2|2|1|1|1\\n" ;;
                  *"get pods -l job-name"*) printf 'k6-pod' ;;
                  *"jsonpath={.status.phase}"*) printf 'Succeeded' ;;
                  *"logs -f"*) echo "k6 output" ;;
                  *"exitCode"*) printf '0' ;;
                esac
                """);
        exe(bin.resolve("curl"), """
                echo "curl $*" >> "$FAKE/curl.log"
                case "$*" in
                  *"/api/v2/alerts"*) printf '%s' "${FAKE_ALERTS:-[]}" ;;
                  *"order_ledger_unbalanced"*) printf '{"status":"success","data":{"result":[{"metric":{},"value":[1,"%s"]}]}}' "${FAKE_UNBALANCED:-0}" ;;
                  *"/api/v1/query"*) printf '{"status":"success","data":{"result":[{"metric":{},"value":[1,"0.3"]}]}}' ;;
                esac
                """);
        exe(bin.resolve("ps"), "echo \"  31337  31337 S+   600 less ops/28-deploy.sh\"\n");
        exe(bin.resolve("git"), """
                case "$*" in
                  *"tag -l"*) printf '%b' "prod/20261128-1221-82c1c75e228b\\n" ;;
                  *rev-parse*) echo 883ee6337883 ;;
                esac
                """);
        exe(bin.resolve("systemctl"), "echo \"systemctl $*\" >> \"$FAKE/systemctl.log\"\n");
        exe(bin.resolve("loginctl"), "echo \"loginctl $*\" >> \"$FAKE/systemctl.log\"\n");
        // 가짜 k6 — 받은 환경 · 인자를 남기고, 계획(K6_EXTRA_FILES)을 읽어 단계마다 결과 줄을 낸다.
        //   FAKE_FAIL=<단계> 그 단계의 첫 줄을 실패로 · FAKE_DROP=<단계> 그 단계의 첫 줄을 내지 않는다 · FAKE_ABORT=1 멈춤 줄 · FAKE_RC 종료 코드
        // [JA] 偽の k6 — 受け取った環境 · 引数を残し、計画を読んで段階ごとに結果行を出す
        exe(tmp.resolve("k6.sh"), """
                { echo "args=$*"; env | grep -E '^(K6_SECRET_ENV|K6_SECRET_NAME|K6_EXTRA_FILES|APP_NS)=' | sort; } > "$FAKE/k6.env"
                echo call >> "$FAKE/k6.calls"
                python3 -I - "$K6_EXTRA_FILES" <<'PY'
                import json, os, sys, urllib.parse
                plan = json.load(open(sys.argv[1]))
                fail, drop, used = os.environ.get("FAKE_FAIL", ""), os.environ.get("FAKE_DROP", ""), set()
                def out(step, key, outcome="ok", data=None, detail=""):
                    if step == drop and step not in used:
                        used.add(step); return
                    if step == fail and step not in used:
                        used.add(step); outcome, detail = "failed", "가짜 실패"
                    r = {"step": step, "key": str(key), "outcome": outcome}
                    if detail: r["detail"] = detail
                    if data: r["data"] = data
                    print('time="x" level=info msg="JOURNEY ' + urllib.parse.quote(json.dumps(r, ensure_ascii=False), safe="!*'()-_.~") + '" source=console')
                for e in plan["signups"]: out("signup", e)
                for i, _ in enumerate(plan["searches"]): out("search", i + 1)
                stage = {"A": "paid", "E": "paid", "B": "canceled", "C": "refunded", "D": "refunded"}
                for p in plan["purchases"]:
                    out("purchase", p["n"], data={"orderId": (5000 if plan["date"].endswith("-30") else int(plan["date"][8:]) * 100) + p["n"], "email": p["email"], "ending": p["ending"], "product": p["product"], "stage": stage[p["ending"]]})
                done = []
                for f in plan["followups"]:
                    out("followup", f["orderId"], data={"stage": "completed", "rejected": f["ending"] == "E"}); done.append(str(f["orderId"]))
                ready = [c for c in plan["reviews"]["candidates"] if c.get("stage") == "completed" or str(c["orderId"]) in done]
                for i in range(plan["reviews"]["count"]):
                    if i < len(ready): out("review", ready[i]["orderId"])
                    else: out("review", "short-%d" % (i + 1), "short")
                for e in plan["withdrawals"]: out("withdrawal", e)
                if os.environ.get("FAKE_ABORT") == "1":
                    out("abort", "", "failed", detail="연속 실패 5번 — 남은 단계를 하지 않는다")
                PY
                exit "${FAKE_RC:-0}"
                """.stripIndent());
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/80-daily-journey.sh").toString()));
        cmd.addAll(List.of(args.length == 0 ? new String[] { "run" } : args));
        Map<String, String> e = new HashMap<>();
        e.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        e.put("FAKE", tmp.toString());
        e.put("HOME", tmp.toString());
        e.put("JOURNEY_DIR", journey.toString());
        e.put("TEXTFILE_DIR", textfile.toString());
        e.put("K6", tmp.resolve("k6.sh").toString());
        e.put("JOURNEY_PRODUCTS", "901,902,903");
        e.put("UTC_HHMM", "2100");
        e.put("NOW_EPOCH", "1796072400");   // 2026-11-30 21:00 UTC
        e.put("PROM", "");
        e.put("ALERTMANAGER", "");
        e.putAll(env);
        return exec(e, cmd);
    }

    private String prom() throws IOException {
        return Files.readString(textfile.resolve("synthetic_journey.prom"));
    }

    private String day(String date) throws IOException {
        return Files.readString(journey.resolve(date + ".json"));
    }

    // ── 계획 ─────────────────────────────────────────────────────────
    // [JA] ── 計画 ──

    @Test
    @DisplayName("🔴 같은 날 · 같은 소금 · 같은 상태 → 같은 계획, 날이나 소금이 다르면 다른 계획 — 그리고 400일 동안 범위를 넘는 수가 하나도 없다")
    void sameSeedSamePlanAndNeverOutOfRange() throws Exception {
        assumeTrue(posix());
        String out = py("""
                st = jp.empty_state()
                a = jp.make_plan("2026-12-25", SALT, st, 3)
                b = jp.make_plan("2026-12-25", SALT, st, 3)
                c = jp.make_plan("2026-12-26", SALT, st, 3)
                d = jp.make_plan("2026-12-25", SALT + "x", st, 3)
                print(a == b, a["seed"] != c["seed"], a["seed"] != d["seed"], SALT in json.dumps(a))
                import datetime
                bad, seen, endings = [], {k: set() for k in jp.RANGES}, {}
                day = datetime.date(2026, 1, 1)
                for i in range(400):
                    p = jp.make_plan((day + datetime.timedelta(days=i)).isoformat(), SALT, st, 3)
                    for k, (lo, hi) in jp.RANGES.items():
                        seen[k].add(p["drawn"][k])
                        if not lo <= p["drawn"][k] <= hi or p["counts"][k] > p["drawn"][k]:
                            bad.append((k, p["drawn"][k], p["counts"][k]))
                    for x in p["purchases"]:
                        endings[x["ending"]] = endings.get(x["ending"], 0) + 1
                        if not 0 <= x["product"] < 3: bad.append(("product", x["product"]))
                    if len(p["signups"]) != p["counts"]["signups"] or len(p["searches"]) != p["counts"]["searches"]: bad.append("len")
                    if any(not e.endswith("@synthetic.invalid") for e in p["signups"]): bad.append("domain")
                print(bad)
                print({k: (min(v), max(v)) for k, v in seen.items()})
                total = sum(endings.values())
                print(sorted(endings), all(abs(endings[n] / total * 100 - w) < 4 for n, w in jp.ENDINGS))
                """);
        String[] lines = out.split("\n");
        assertThat(lines[0]).isEqualTo("True True True False");
        assertThat(lines[1]).isEqualTo("[]");
        // 범위의 양 끝이 실제로 나온다 — 뽑기가 한쪽으로 몰리지 않았다
        // [JA] 範囲の両端が実際に出る
        assertThat(lines[2]).isEqualTo("{'signups': (0, 50), 'withdrawals': (0, 10), 'searches': (1, 100), 'purchases': (1, 20), 'reviews': (0, 20)}");
        assertThat(lines[3]).as("결말 A 40 · B 15 · C 20 · D 10 · E 15 (±4%p)").isEqualTo("['A', 'B', 'C', 'D', 'E'] True");
    }

    @Test
    @DisplayName("🔴 상태에 맞춰 줄인다 — 계정 상한 · 탈퇴는 7일 넘고 따라갈 주문 · 안 쓴 리뷰가 없는 계정만 · 합성 상품이 없으면 구입 0 · 받은 주문이 없으면 리뷰 0")
    void reducesByState() throws Exception {
        assumeTrue(posix());
        String out = py("""
                def find(pred, state, products=3, **kw):
                    import datetime
                    day = datetime.date(2026, 12, 20)
                    for i in range(200):
                        p = jp.make_plan((day + datetime.timedelta(days=i)).isoformat(), SALT, state, products, **kw)
                        if pred(p): return p
                    raise SystemExit("조건에 맞는 날이 없다")
                # ① 상한 — 계정 298 이면 가입은 2 까지
                st = jp.empty_state(); st["accounts"] = [acct(i, "2026-12-19") for i in range(298)]
                p = find(lambda p: p["drawn"]["signups"] > 2, st)
                print(p["counts"]["signups"], [r["why"] for r in p["reduced"] if r["step"] == "signups"])
                # ② 탈퇴 — 오래된 계정 넷: 하나는 따라갈 주문, 하나는 안 쓴 리뷰, 하나는 이미 탈퇴 → 후보 하나. 새 계정은 후보가 아니다
                st = jp.empty_state()
                st["accounts"] = [acct(1, "2026-11-01"), acct(2, "2026-11-01"), acct(3, "2026-11-01"), acct(4, "2026-11-01", "2026-11-20"), acct(5, "2026-12-19")]
                st["orders"] = [order(11, 2, "A", "paid"), order(12, 3, "A", "completed")]
                p = find(lambda p: p["drawn"]["withdrawals"] >= 2, st)
                print(p["withdrawals"], [r["why"] for r in p["reduced"] if r["step"] == "withdrawals"])
                print(all(x["email"] != "old-01@synthetic.invalid" and x["email"] != "old-04@synthetic.invalid" for x in p["purchases"]))
                # ③ 합성 상품 0 → 구입 0, 받은 주문 없음 → 리뷰 0
                p = find(lambda p: p["drawn"]["reviews"] > 0, jp.empty_state(), products=0)
                print(p["counts"]["purchases"], p["counts"]["reviews"], sorted(r["why"] for r in p["reduced"] if r["step"] in ("purchases", "reviews")))
                # ④ 계정이 하나도 없고 오늘 가입도 0 인 날 → 구입 0
                p = find(lambda p: p["counts"]["signups"] == 0, jp.empty_state())
                print(p["counts"]["purchases"], [r["why"] for r in p["reduced"] if r["step"] == "purchases"])
                # ⑤ 날을 건너는 주문 — 끝나지 않은 것만, 오늘 만든 것은 빼고. 리뷰 후보는 A · E 만
                st = jp.empty_state(); st["accounts"] = [acct(1, "2026-12-01")]
                st["orders"] = [order(21, 1, "A", "paid"), order(22, 1, "C", "refunded"), order(23, 1, "E", "completed"), order(24, 1, "A", "paid", created="2026-12-25"),
                                order(25, 1, "A", "completed", reviewed=True)]
                p = jp.make_plan("2026-12-25", SALT, st, 3)
                print([f["orderId"] for f in p["followups"]], [c["orderId"] for c in p["reviews"]["candidates"]])
                """);
        assertThat(out.split("\n")).containsExactly(
                "2 ['cap']",
                "['old-01@synthetic.invalid'] ['candidates']",
                "True",
                "0 0 ['no-products', 'no-received-orders']",
                "0 ['no-accounts']",
                "[21] [21, 23]");
    }

    @Test
    @DisplayName("ONLY — 범위 안의 작은 수로만 줄인다(P4 의 손 실행): 범위를 넘는 수 · 모르는 이름은 거절")
    void onlyStaysInsideTheRanges() throws Exception {
        assumeTrue(posix());
        assertThat(run(Map.of("ONLY", "signups=1,purchases=1,searches=3,reviews=0,withdrawals=0"), "plan").out())
                .contains("行う数:   登録 1 · 退会 0 · 検索 3 · 購入 1 · レビュー 0").contains("何も送らない");
        Run over = run(Map.of("ONLY", "signups=51"), "plan");
        assertThat(over.code()).isNotZero();
        assertThat(over.out()).contains("0 ~ 50 の中でなければならない");
        assertThat(run(Map.of("ONLY", "orders=1"), "plan").code()).isNotZero();
        assertThat(run(Map.of("ACCOUNT_CAP", "301"), "plan").out()).contains("ACCOUNT_CAP は 300 以下");
        assertThat(tmp.resolve("k6.calls")).doesNotExist();
    }

    // ── 판정 ─────────────────────────────────────────────────────────
    // [JA] ── 判定 ──

    @Test
    @DisplayName("🔴 거절돼야 할 단계(발송 뒤 취소)가 받아들여지면 실패 — 배송 취소 409 · 환불 400 만 통과, 200 이 하나라도 있으면 실패")
    void expectedRejectionThatSucceedsIsAFailure() throws Exception {
        assumeTrue(posix() && has("node"));
        String out = node("""
                const j = (a, b) => s.judgeRejection(a, b).outcome;
                console.log(j(409, 400), j(200, 400), j(409, 200), j(200, 200), j(404, 400), j(409, 500));
                console.log(s.judgeRejection(200, 400).detail);
                console.log(s.pickedUp('PENDING'), s.pickedUp('INFO_RECEIVED'), s.pickedUp('PICKED_UP'), s.pickedUp('DELIVERED'), s.pickedUp(''), s.pickedUp(undefined));
                console.log(s.reached('DISPATCHED', 'PAID'), s.reached('PAID', 'PAID'), s.reached('NOT_PROCESSED', 'PAID'), s.reached('CANCELED', 'PAID'), s.reached('REFUNDED', 'PAID'));
                console.log(s.waitOutcome(true, 59000), s.waitOutcome(true, 61000), s.waitOutcome(true, 301000), s.waitOutcome(false, 1000));
                console.log(s.shouldAbort(4, 2) === '', s.shouldAbort(5, 0), s.shouldAbort(0, 3));
                console.log(s.confirmToken([{links: ['https://x/help']}, {links: ['https://www.example.com/user-service/registrationConfirm?token=abc-123&x=1']}]),
                            s.confirmToken([{links: ['https://x/registrationConfirm?lang=ko&token=zz']}]), s.confirmToken([{links: []}]), s.confirmToken(null));
                console.log(s.usernameFor('sj-20261225-01-395810@synthetic.invalid'), s.usernameFor('sj-20261225-01-395810@synthetic.invalid').length <= 20);
                console.log(s.daysBetween('2026-12-25', '2027-01-01'), s.STUCK_AFTER_DAYS);
                """);
        assertThat(out.split("\n")).containsExactly(
                "ok failed failed failed failed failed",
                "配送取消が 200(期待 409)",
                "false false true true false false",
                "true true false false false",
                "ok slow failed failed",
                "true 連続失敗 5回 5xx が 3回",
                "abc-123 zz null null",
                "sj2026122501395810 true",
                "7 7");
    }

    @Test
    @DisplayName("🔴 계획에 있는데 결과가 없는 단계는 실패 — 조용히 빠진 가입 · 구입 · 검색을 성공으로 세지 않는다. 멈춤 줄이 있으면 aborted")
    void missingResultLinesAreFailures() throws Exception {
        assumeTrue(posix() && has("node"));
        // k6 가 내는 줄(node 의 resultLine)을 파이썬이 그대로 읽는다 — 로그 형식이 raw 든 logfmt 든
        // [JA] k6 が出す行を Python がそのまま読む — ログ形式が raw でも logfmt でも
        String line = node("console.log(s.resultLine({step: 'signup', key: 'a b@synthetic.invalid', outcome: 'ok', detail: '따옴표 \" 와 한글'}))");
        assertThat(line).startsWith("JOURNEY %7B").doesNotContain("\"").doesNotContain(" 와");
        Files.writeString(tmp.resolve("line.txt"), "time=\"x\" level=info msg=\"" + line + "\" source=console\n" + line + "\n");
        String out = py("""
                got = jp.results_from_log(open("%s", encoding="utf-8").read())
                print(len(got), got[0] == got[1], got[0]["key"], got[0]["detail"])
                plan = {"seed": "s", "drawn": {}, "counts": {}, "reduced": [], "signups": ["n1@synthetic.invalid", "n2@synthetic.invalid"], "searches": [1, 2, 3],
                        "purchases": [{"n": 1, "email": "n1@synthetic.invalid", "product": 0, "ending": "A"}], "followups": [{"orderId": 7, "email": "old-01@synthetic.invalid", "ending": "E", "stage": "paid", "rejected": False, "created": "2026-12-01"}],
                        "reviews": {"count": 2, "candidates": []}, "withdrawals": []}
                st = jp.empty_state(); st["accounts"] = [acct(1, "2026-12-01")]; st["orders"] = [order(7, 1, "E", "paid")]
                full = [{"step": "signup", "key": "n1@synthetic.invalid", "outcome": "ok"}, {"step": "signup", "key": "n2@synthetic.invalid", "outcome": "slow"},
                        {"step": "search", "key": "1", "outcome": "ok"}, {"step": "search", "key": "2", "outcome": "ok"}, {"step": "search", "key": "3", "outcome": "ok"},
                        {"step": "purchase", "key": "1", "outcome": "ok", "data": {"orderId": 9, "email": "n1@synthetic.invalid", "ending": "A", "product": 0, "stage": "paid"}},
                        {"step": "followup", "key": "7", "outcome": "ok", "data": {"stage": "completed", "rejected": True}},
                        {"step": "review", "key": "7", "outcome": "ok"}, {"step": "review", "key": "short-2", "outcome": "short"}]
                new, s = jp.apply_results("2026-12-25", st, plan, full)
                print(s["result"], s["steps"]["signup"], len(new["accounts"]), [(o["orderId"], o["stage"], o["rejected"], o["reviewed"]) for o in new["orders"]])
                for drop in ("signup", "search", "purchase", "followup", "review"):
                    part = list(full); part.remove(next(r for r in part if r["step"] == drop))
                    _, s = jp.apply_results("2026-12-25", st, plan, part)
                    print(drop, s["result"], s["steps"][drop]["failed"])
                _, s = jp.apply_results("2026-12-25", st, plan, full + [{"step": "abort", "key": "", "outcome": "failed", "detail": "5xx 가 3번"}])
                print(s["result"], s["reason"])
                _, s = jp.apply_results("2026-12-25", st, plan, full, k6_exit=107)
                print(s["result"], s["reason"])
                _, s = jp.apply_results("2026-12-25", st, plan, full + [{"step": "nope", "outcome": "ok"}])
                print(len(s["problems"]))
                bad = [dict(r, outcome="failed", detail="발송 뒤 취소가 거절되지 않았다") if r["step"] == "followup" else r for r in full]
                new, s = jp.apply_results("2026-12-25", st, plan, bad)
                print(s["result"], "거절되지 않았다" in s["reason"])
                """.formatted(tmp.resolve("line.txt")));
        assertThat(out.split("\n")).containsExactly(
                "2 True a b@synthetic.invalid 따옴표 \" 와 한글",
                "ok {'ok': 1, 'failed': 0, 'slow': 1, 'short': 0} 3 [(7, 'completed', True, True), (9, 'paid', False, False)]",
                "signup failed 1", "search failed 1", "purchase failed 1", "followup failed 1", "review failed 1",
                "aborted 5xx 가 3번",
                "failed k6 が 107 で終わった",
                "1",
                "failed True");
    }

    // ── 실행 ─────────────────────────────────────────────────────────
    // [JA] ── 実行 ──

    @Test
    @DisplayName("한 바퀴 — 점검 통과 → 계획 → k6(열쇠는 secretKeyRef 이름으로만 · 계획 파일을 함께) → 그날 파일 · 상태 · 지표, 다음 날은 어제의 주문을 따라가 리뷰까지")
    void fullRoundAndTheNextDay() throws Exception {
        assumeTrue(posix());
        Map<String, String> small = Map.of("ONLY", "signups=2,purchases=3,searches=4,reviews=2,withdrawals=0");
        Run first = run(small);
        assertThat(first.code()).as(first.out()).isZero();
        assertThat(first.out()).contains("点検通過").contains("行う数:   登録 2 · 退会 0 · 検索 4 · 購入 3 · レビュー 0").contains("· ok —");
        String env = Files.readString(tmp.resolve("k6.env"));
        assertThat(env).contains("K6_SECRET_ENV=SYNTHETIC_JOURNEY_KEY").contains("K6_SECRET_NAME=ecommerce-secrets")
                .contains("journey-plan.json").contains("-e SYNTHETIC=daily-journey").contains("-e PRODUCTS=901,902,903")
                .contains("ops/k6/journey.js").doesNotContain("kkkk");
        String state = Files.readString(journey.resolve("state.json"));
        assertThat(state).contains("@synthetic.invalid").contains("\"orderId\": 5001").doesNotContainIgnoringCase("password").doesNotContain("kkkk");
        assertThat(day("2026-11-30")).contains("\"result\": \"ok\"").contains("\"seed\"").contains("\"drawn\"").contains("\"reduced\"");
        assertThat(prom()).contains("synthetic_journey_step_total{step=\"signup\",outcome=\"ok\"} 2")
                .contains("synthetic_journey_step_total{step=\"purchase\",outcome=\"ok\"} 3")
                .contains("synthetic_journey_step_total{step=\"review\",outcome=\"failed\"} 0")
                .contains("synthetic_journey_last_outcome{result=\"ok\"} 1")
                .contains("synthetic_journey_last_run_failed_steps 0")
                .contains("synthetic_journey_last_success_timestamp 1796072400");
        // 소금은 600 · 저장소 밖 · 출력에 없다. [JA] ソルトは 600 · リポジトリ外 · 出力に無い
        Path salt = journey.resolve("salt");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(salt))).isEqualTo("rw-------");
        assertThat(first.out()).doesNotContain(Files.readString(salt));

        // 같은 날 다시 — 건너뜀(같은 이름으로 또 가입하지 않는다). [JA] 同じ日にもう一度 — スキップ
        Run again = run(small);
        assertThat(again.code()).isZero();
        assertThat(again.out()).contains("スキップ — once:");
        assertThat(Files.readAllLines(tmp.resolve("k6.calls"))).hasSize(1);
        assertThat(day("2026-11-30")).contains("\"result\": \"ok\"");

        // 다음 날 — 어제의 A · E 주문을 따라가고(가짜 k6 는 모두 완료로 답한다) 그 주문에 리뷰를 쓴다. 계수기는 쌓인다
        // [JA] 翌日 — 昨日の A · E 注文を追い、その注文にレビューを書く。カウンターは積み上がる
        Map<String, String> next = new HashMap<>(small);
        next.put("NOW_EPOCH", "1796158800");
        Run second = run(next);
        assertThat(second.code()).as(second.out()).isZero();
        String open = py("""
                st = json.load(open("%s"))
                print(sum(1 for o in st["orders"] if o["created"] == "2026-11-30" and o["ending"] in ("A", "E")),
                      sum(1 for o in st["orders"] if o["created"] == "2026-11-30" and o["stage"] == "completed"),
                      sum(1 for o in st["orders"] if o["reviewed"]), len(st["accounts"]))
                """.formatted(journey.resolve("state.json")));
        String[] n = open.split(" ");
        assertThat(n[1]).as("어제의 A · E 주문은 모두 완료").isEqualTo(n[0]);
        assertThat(n[3]).isEqualTo("4");
        assertThat(Integer.parseInt(n[2])).isEqualTo(Math.min(2, Integer.parseInt(n[0])));
        assertThat(prom()).contains("synthetic_journey_step_total{step=\"signup\",outcome=\"ok\"} 4")
                .contains("synthetic_journey_last_success_timestamp 1796158800");
        assertThat(run(Map.of(), "report").out()).contains("直近 7 回").contains("合成アカウント 4");
    }

    @Test
    @DisplayName("🔴 스위치가 꺼져 있거나 열쇠가 없으면 건너뛴다 — k6 를 부르지 않고, 실패가 아니며, 지표의 '마지막 결과' 를 만들지 않는다")
    void skipsWithoutSwitchOrKey() throws Exception {
        assumeTrue(posix());
        Run off = run(Map.of("FAKE_SWITCH", "false"));
        assertThat(off.code()).isZero();
        assertThat(off.out()).contains("スキップ — switch: SYNTHETIC_JOURNEY_ENABLED が true でない(false)");
        assertThat(run(Map.of("FAKE_SWITCH", "")).out()).contains("true でない(なし)");
        Run shortKey = run(Map.of("FAKE_KEY_LEN", "31"));
        assertThat(shortKey.out()).contains("スキップ — switch: 鍵").contains("長さ 31").doesNotContain("kkkkkkkk");
        assertThat(run(Map.of("FAKE_KEY_LEN", "0")).out()).contains("長さ 0");
        assertThat(tmp.resolve("k6.calls")).doesNotExist();
        assertThat(prom()).contains("synthetic_journey_last_run_timestamp_seconds{result=\"skipped\"}")
                .doesNotContain("synthetic_journey_last_outcome{").doesNotContain("synthetic_journey_last_success_timestamp 1");
        assertThat(Files.readAllLines(journey.resolve("runs.jsonl"))).hasSize(4).allMatch(l -> l.contains("\"result\": \"skipped\""));
    }

    @Test
    @DisplayName("🔴 실패한 날 — 종료 1 · 지표에 실패 단계 수, 다음 건너뜀은 그 '마지막 결과' 를 덮지 않고, 두 번 이어지면 ack 까지 돌지 않는다")
    void failuresStayVisibleAndStopAfterTwo() throws Exception {
        assumeTrue(posix());
        Map<String, String> small = Map.of("ONLY", "signups=2,purchases=2,searches=3,reviews=0,withdrawals=0", "FAKE_FAIL", "purchase");
        Run failed = run(small);
        assertThat(failed.code()).as(failed.out()).isEqualTo(1);
        assertThat(failed.out()).contains("· failed — purchase 1: 가짜 실패");
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"failed\"} 1").contains("synthetic_journey_last_run_failed_steps 1")
                .contains("synthetic_journey_step_total{step=\"purchase\",outcome=\"failed\"} 1")
                .doesNotContain("synthetic_journey_last_success_timestamp 1");
        // 실패해도 만들어진 계정 · 주문은 상태에 남는다(내일 다시 본다)
        // [JA] 失敗しても作られたアカウント · 注文は状態に残る
        assertThat(Files.readString(journey.resolve("state.json"))).contains("\"orderId\": 5001");

        // 다음 날: 결과 줄이 빠진 가입 → 실패(두 번째)
        // [JA] 翌日: 結果行が抜けた登録 → 失敗(二回目)
        Run dropped = run(Map.of("ONLY", "signups=2,purchases=0,searches=3,reviews=0,withdrawals=0", "FAKE_DROP", "signup", "NOW_EPOCH", "1796158800"));
        assertThat(dropped.code()).isEqualTo(1);
        assertThat(dropped.out()).contains("結果がない(実行されなかった)");

        // 사흘째: 직전 두 번 실패 → 건너뜀, '마지막 결과' 는 failed 그대로. 자기 경보(SyntheticJourneyFailed)로는 막히지 않는다
        // [JA] 三日目: 直前二回の失敗 → スキップ、「最後の結果」は failed のまま
        Map<String, String> third = Map.of("NOW_EPOCH", "1796245200", "ALERTMANAGER", "http://am",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"SyntheticJourneyFailed\",\"severity\":\"warning\"}}]");
        Run skipped = run(third);
        assertThat(skipped.code()).isZero();
        assertThat(skipped.out()).contains("スキップ — aborts: 直前 2 回が中断").contains("./ops/80-daily-journey.sh ack");
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"failed\"} 1").doesNotContain("last_outcome{result=\"skipped\"}");
        assertThat(Files.readAllLines(tmp.resolve("k6.calls"))).hasSize(2);

        assertThat(run(Map.of("NOW_EPOCH", "1796245200"), "ack").out()).contains("確認済みにした");
        Run after = run(third);
        assertThat(after.code()).as(after.out()).isZero();
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"ok\"} 1").contains("synthetic_journey_last_run_failed_steps 0");
        // 다른 경보가 울리면 건너뛴다. [JA] 他のアラートが鳴っていればスキップ
        assertThat(run(Map.of("NOW_EPOCH", "1796331600", "ALERTMANAGER", "http://am",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"LedgerUnbalanced\",\"severity\":\"critical\"}}]")).out())
                .contains("スキップ — alerts: 鳴っている警報 — LedgerUnbalanced");
        // 꺼 둔 ops/70 의 DailyLoadMissing 은 막지 않는다 — 막으면 여정이 영영 돌지 않는다(2026-12-29 운영 첫 실행)
        // [JA] 止めてある ops/70 の DailyLoadMissing では止まらない — 止めると旅が永久に動かない
        Run missing = run(Map.of("NOW_EPOCH", "1796418000", "ALERTMANAGER", "http://am",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"DailyLoadMissing\",\"severity\":\"warning\"}}]"));
        assertThat(missing.out()).contains("点検通過").doesNotContain("スキップ");
    }

    @Test
    @DisplayName("🔴 도중 멈춤 → aborted, k6 가 0 밖으로 끝나면 failed, 끝난 뒤 원장의 균형이 깨져 있으면 단계가 모두 통과해도 failed")
    void abortedExitCodeAndLedger() throws Exception {
        assumeTrue(posix());
        String only = "signups=1,purchases=1,searches=1,reviews=0,withdrawals=0";
        Run aborted = run(Map.of("ONLY", only, "FAKE_ABORT", "1", "FAKE_RC", "108"));
        assertThat(aborted.code()).isEqualTo(1);
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"aborted\"} 1");
        assertThat(Files.readString(journey.resolve("runs.jsonl"))).contains("\"result\": \"aborted\"").contains("연속 실패 5번");

        Run crashed = run(Map.of("ONLY", only, "FAKE_RC", "107", "NOW_EPOCH", "1796158800"));
        assertThat(crashed.code()).isEqualTo(1);
        assertThat(crashed.out()).contains("· failed — k6 が 107 で終わった");

        run(Map.of("NOW_EPOCH", "1796158800"), "ack");
        Run ledger = run(Map.of("ONLY", only, "NOW_EPOCH", "1796245200", "PROM", "http://prom", "FAKE_UNBALANCED", "2"));
        assertThat(ledger.code()).as(ledger.out()).isEqualTo(1);
        assertThat(ledger.out()).contains("· failed — 元帳の均衡が崩れた(order_ledger_unbalanced 2)");
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"failed\"} 1");
        // ack 뒤의 실패는 한 번 — 다음 날은 다시 돌고, 균형이 맞으면 성공으로 돌아온다
        // [JA] ack 後の失敗は一回 — 翌日はまた動き、釣り合っていれば成功に戻る
        Run balanced = run(Map.of("ONLY", only, "NOW_EPOCH", "1796331600", "PROM", "http://prom"));
        assertThat(balanced.code()).as(balanced.out()).isZero();
        assertThat(prom()).contains("synthetic_journey_last_outcome{result=\"ok\"} 1").doesNotContain("last_outcome{result=\"failed\"}");
    }

    @Test
    @DisplayName("운영 — DATE · PACE 를 바꾸지 못한다, 타이머는 21:00 UTC · timer-off 는 유닛을 끈다")
    void prodGuardsAndTimer() throws Exception {
        assumeTrue(posix());
        Map<String, String> prod = Map.of("FAKE_URL", "https://www.ysyproject.com", "KUBECONFIG", tmp.resolve("kube").toString());
        Files.writeString(tmp.resolve("kube"), "x");
        assertThat(run(merge(prod, "DATE", "2026-12-01"), "plan").out()).contains("運用では DATE を渡さない");
        assertThat(run(merge(prod, "PACE", "0"), "plan").out()).contains("運用では PACE を変えない");
        // 운영은 Prometheus · Alertmanager 가 기본으로 잡힌다 — 닿지 못하면 건너뛴다(가짜 curl 은 답한다)
        // [JA] 運用では Prometheus · Alertmanager が既定で入る — 届かなければスキップする(偽の curl は答える)
        Run on = run(prod, "timer-on");
        assertThat(on.code()).as(on.out()).isZero();
        Path units = tmp.resolve(".config/systemd/user");
        assertThat(Files.readString(units.resolve("daily-journey.timer"))).contains("OnCalendar=*-*-* 21:00:00 UTC");
        assertThat(Files.readString(units.resolve("daily-journey.service"))).contains("80-daily-journey.sh run").contains("JOURNEY_DIR=" + journey);
        assertThat(Files.readString(tmp.resolve("systemctl.log"))).contains("enable --now daily-journey.timer");
        assertThat(run(prod, "timer-off").out()).contains("SyntheticJourneyMissing");
        assertThat(Files.readString(tmp.resolve("systemctl.log"))).contains("disable --now daily-journey.timer");
    }

    private static Map<String, String> merge(Map<String, String> base, String k, String v) {
        Map<String, String> m = new HashMap<>(base);
        m.put(k, v);
        return m;
    }

    // ── k6 Job 대역 · 시나리오 ──────────────────────────────────────────────
    // [JA] ── k6 Job の代役 · シナリオ ──

    @Test
    @DisplayName("🔴 k6 Job — 열쇠는 secretKeyRef 로만(값이 Job 명세 · 인자에 없다) · 계획 파일은 시나리오 옆에, 이상한 키 이름은 거절")
    void k6JobTakesTheKeyBySecretRefOnly() throws Exception {
        assumeTrue(posix());
        Path plan = tmp.resolve("journey-plan.json");
        Files.writeString(plan, "{}");
        Map<String, String> env = new HashMap<>();
        env.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        env.put("FAKE", tmp.toString());
        env.put("K6_SECRET_ENV", "SYNTHETIC_JOURNEY_KEY");
        env.put("K6_EXTRA_FILES", plan.toString());
        List<String> cmd = List.of("bash", repoRoot().resolve("ops/tools/k6-job.sh").toString(), "run", "-e", "GATEWAY=https://gw", "ops/k6/journey.js");
        Run r = exec(env, cmd);
        assertThat(r.code()).as(r.out()).isZero();
        String applied = Files.readString(tmp.resolve("applied.yaml"));
        assertThat(applied).contains("- { name: SYNTHETIC_JOURNEY_KEY, valueFrom: { secretKeyRef: { name: ecommerce-secrets, key: SYNTHETIC_JOURNEY_KEY } } }")
                .contains("- { name: SSL_CERT_FILE, value: /ca/ca.crt }").doesNotContain("SYNTHETIC_JOURNEY_KEY=");
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("--from-file=journey-plan.json=" + plan).contains("--from-file=journey.js=");
        // 열쇠 없이 부르면 secretKeyRef 가 없다(다른 시험들은 그대로)
        // [JA] 鍵なしで呼べば secretKeyRef は無い
        env.remove("K6_SECRET_ENV");
        exec(env, cmd);
        assertThat(Files.readString(tmp.resolve("applied.yaml"))).doesNotContain("secretKeyRef");
        env.put("K6_SECRET_ENV", "KEY=value");
        assertThat(exec(env, cmd).out()).contains("K6_SECRET_ENV は空白で区切ったキー名");
        env.put("K6_SECRET_ENV", "SYNTHETIC_JOURNEY_KEY");
        env.put("K6_EXTRA_FILES", tmp.resolve("none.json").toString());
        assertThat(exec(env, cmd).out()).contains("K6_EXTRA_FILES のファイルがない");
    }

    @Test
    @DisplayName("🔴 시나리오 — 열쇠 · 비밀번호 · 토큰을 찍지 않는다 · 열쇠 머리는 가입과 우편함에만 · 결제수단은 synthetic · 지표 표지는 daily-journey · 점검 다섯은 ops/70 과 한 파일")
    void scenarioKeepsSecretsOutAndSharesThePreflight() throws Exception {
        String js = Files.readString(repoRoot().resolve("ops/k6/journey.js"));
        // 찍는 곳은 결과 줄 하나뿐 — 그 줄에 열쇠 · 비밀번호 · 토큰 변수가 들어가지 않는다
        // [JA] 出力は結果行だけ — その行に鍵 · パスワード · トークンの変数が入らない
        List<String> prints = js.lines().filter(l -> l.contains("console.")).toList();
        assertThat(prints).isNotEmpty().allMatch(l -> l.contains("console.log(resultLine("));
        assertThat(prints).noneMatch(l -> l.contains("KEY") && !l.contains("SYNTHETIC_JOURNEY_KEY)が"))
                .noneMatch(l -> l.contains("password") || l.contains("access") || l.contains("token"));
        assertThat(js.lines().filter(l -> l.contains("record(")).toList())
                .noneMatch(l -> l.contains("passwordFor") || l.contains("access)") || l.contains("token"));
        assertThat(js.split("'X-Synthetic-Key': KEY", -1)).as("열쇠 머리는 가입 · 우편함 두 곳").hasSize(3);
        assertThat(js).contains("paymentMethod: 'synthetic'").contains("/order-service/api/order/payment/synthetic/confirm")
                .contains("judgeRejection(cancel.status, back.status)").contains("Object.assign({}, baseHeaders(), { 'X-Synthetic': PROBE }, extra)")
                .doesNotContain("search-log").doesNotContain("User-Synthetic").doesNotContain("insecureSkipTLSVerify");
        assertThat(Files.readString(repoRoot().resolve("ops/k6/journey-plan.js"))).contains("export const PROBE = 'daily-journey';").doesNotContain("from 'k6");
        assertThat(Files.readString(repoRoot().resolve("common/src/main/java/com/project/common/observability/SyntheticTraffic.java")))
                .contains("\"daily-journey\"");

        for (String script : List.of("ops/70-daily-load.sh", "ops/80-daily-journey.sh")) {
            String sh = Files.readString(repoRoot().resolve(script));
            assertThat(sh).as(script).contains("source \"$HERE/tools/run-preflight.sh\"").doesNotContain("check_deploy() {").doesNotContain("check_alerts() {");
        }
        String sh = Files.readString(repoRoot().resolve("ops/80-daily-journey.sh"));
        // 경보를 묵음하지 않는다 · 열쇠 값을 변수에 담지 않는다(길이만)
        // [JA] アラートを黙らせない · 鍵の値を変数に入れない(長さだけ)
        assertThat(sh).doesNotContain("/api/v2/silences").doesNotContain("amtool").contains("| base64 -d 2>/dev/null | wc -c");
        String rules = Files.readString(repoRoot().resolve("observability/alert-rules.yml"));
        assertThat(rules).contains("alert: SyntheticJourneyFailed").contains("alert: SyntheticJourneyMissing")
                .contains("synthetic_journey_last_success_timestamp").contains("synthetic_journey_last_run_failed_steps");
        String planner = Files.readString(repoRoot().resolve("ops/tools/journey_plan.py"));
        for (String metric : List.of("synthetic_journey_step_total", "synthetic_journey_last_outcome", "synthetic_journey_last_run_failed_steps",
                "synthetic_journey_last_success_timestamp")) {
            assertThat(planner).contains(metric);
        }
    }
}
