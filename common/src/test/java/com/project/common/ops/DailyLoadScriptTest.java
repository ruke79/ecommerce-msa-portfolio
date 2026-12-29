package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 매일 트래픽 시험(ops/70 · docs/106) — 시작 전 점검 다섯이 각자 건너뛰게 하고 까닭을 남기는가, 결과 파일 · textfile 지표의 모양,
 * 멈춤 두 번 뒤에는 사람이 볼 때까지 돌지 않는가, 운영에서는 ops/53 을 읽기 모드로만 부르는가.
 *
 * <p>틀리면 조용하다: 점검이 빠지면 배포 · 사고 중인 운영에 부하가 얹히고, 지표가 앞 값을 이어받지 못하면 DailyLoadMissing 이 건너뛴 날마다
 * 울리거나(성공 시각이 지워짐) 영영 울지 않는다.
 *
 * <p>[JA] 毎日のトラフィック試験 — 開始前の五つの点検がそれぞれスキップさせ理由を残すか、結果ファイル · textfile 指標の形、
 *      停止二回の後は人が見るまで回らないか、本番では ops/53 を読み取りモードでだけ呼ぶか。
 */
@DisplayName("ops/70 매일 트래픽 시험")
class DailyLoadScriptTest {

    @TempDir
    Path tmp;

    private Path daily;
    private Path textfile;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/env"));
    }

    private void exe(Path file, String body) throws IOException {
        Files.writeString(file, "#!/bin/bash\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private record Run(int code, String out) {}

    /** 요약 — 측정 구간 요청 600 · 실패 비율 · 전체 p99 · 종류 둘. [JA] 要約 — 測定区間のリクエスト 600 · 失敗比率 · 全体 p99 · 種類二つ。 */
    private static String summary(double failed, double p99) {
        return """
                {"metrics":{"http_reqs{scenario:measure}":{"count":600,"rate":1.1},
                 "http_req_failed{scenario:measure}":{"passes":0,"fails":600,"value":%s},
                 "http_req_duration{scenario:measure}":{"p(95)":80.5,"p(99)":%s},
                 "http_req_duration{scenario:measure,name:home}":{"p(95)":9.0,"p(99)":15.0},
                 "http_reqs{scenario:measure,name:home}":{"count":150},
                 "errors_5xx{name:home}":{"count":0},
                 "http_req_duration{scenario:measure,name:suggest}":{"p(95)":6.0,"p(99)":7.5},
                 "http_reqs{scenario:measure,name:suggest}":{"count":60},
                 "http_req_duration{scenario:measure,name:filter_search}":{"p(95)":0,"p(99)":0},
                 "http_reqs{scenario:measure,name:filter_search}":{"count":0}}}
                """.formatted(failed, p99);
    }

    @BeforeEach
    void fakes() throws IOException {
        daily = tmp.resolve("daily");
        textfile = Files.createDirectories(tmp.resolve("textfile"));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        exe(bin.resolve("kubectl"), """
                echo "kubectl $*" >> "$FAKE/kubectl.log"
                case "$*" in
                  *"get configmap ecommerce-config"*) printf '%s' "${FAKE_URL-https://shop.lab}" ;;
                  *"get configmap hpa-trial"*) [ "${FAKE_HPA:-0}" = 1 ] || exit 1; echo "configmap/hpa-trial" ;;
                  *"get deploy -o jsonpath"*) printf '%b' "${FAKE_DEPLOYS:-catalog-service|3|3|1|1|1\\ngateway-server|2|2|1|1|1\\n}" ;;
                esac
                """);
        exe(bin.resolve("curl"), """
                echo "curl $*" >> "$FAKE/curl.log"
                case "$*" in
                  *"/api/v2/alerts"*) [ "${FAKE_AM_FAIL:-0}" = 1 ] && exit 7; printf '%s' "${FAKE_ALERTS:-[]}" ;;
                  *"/api/v1/query"*) [ "${FAKE_PROM_FAIL:-0}" = 1 ] && exit 7
                      printf '{"status":"success","data":{"result":[{"metric":{},"value":[1,"%s"]}]}}' "${FAKE_GW_RPS:-0.3}" ;;
                esac
                """);
        // 가짜 ps(ops/tools/deploy-running.sh 가 읽는다) — FAKE_DEPLOYING: 1 = 2분째 도는 ops/28 · T = 5일 전 Ctrl+Z 로 멈춘 것 ·
        // old = 4시간째 도는 것. 늘 `less ops/28-deploy.sh` 한 줄이 있다 — 그것은 배포가 아니다.
        // [JA] 偽の ps — FAKE_DEPLOYING: 1 = 2 分目の ops/28 · T = 5 日前に Ctrl+Z で止まったもの · old = 4 時間目。`less ops/28-deploy.sh` の行は常にある — デプロイではない。
        exe(bin.resolve("ps"), """
                echo "  31337  31337 S+   600 less ops/28-deploy.sh"
                case "${FAKE_DEPLOYING:-0}" in
                  1)   echo "  4242  4242 S+   125 bash ./ops/28-deploy.sh local latest" ;;
                  T)   echo "  4242  4242 T    432000 bash ops/28-deploy.sh local latest" ;;
                  old) echo "  4242  4242 S    14400 /bin/bash ops/28-deploy.sh local latest" ;;
                esac
                """);
        exe(bin.resolve("git"), """
                case "$*" in
                  *"tag -l"*) printf '%b' "${FAKE_TAGS:-prod/20261128-1221-82c1c75e228b\\nprod/20261129-0114-2107e61454c5\\n}" ;;
                  *rev-parse*) echo 883ee6337883 ;;
                esac
                """);
        exe(bin.resolve("systemctl"), "echo \"systemctl $*\" >> \"$FAKE/systemctl.log\"\n");
        exe(bin.resolve("loginctl"), "echo \"loginctl $*\" >> \"$FAKE/systemctl.log\"\n");
        // 가짜 ops/53 — 받은 환경을 남기고, FAKE_RC 로 끝나며 그 전에 결과 폴더 · 요약을 쓴다(FAKE_NO_DIR=1 이면 쓰지 않는다)
        // [JA] 偽の ops/53 — 受け取った環境を残し、FAKE_RC で終わり、その前に結果フォルダ · 要約を書く(FAKE_NO_DIR=1 なら書かない)
        exe(tmp.resolve("ops53.sh"), """
                { echo "args=$*"; env | grep -E '^(PROD_READONLY|RATE|CLIENT_IPS|GATEWAY|K6|PROM|ALERTMANAGER|YES|APP_NS)=' | sort; } > "$FAKE/ops53.env"
                echo call >> "$FAKE/ops53.calls"
                if [ "${FAKE_NO_DIR:-0}" != 1 ]; then
                  d="$OUT/daily-$(date -u +%Y%m%dT%H%M%S)-$RANDOM"; mkdir -p "$d"
                  printf '%s' "$FAKE_SUMMARY" > "$d/summary.json"
                fi
                exit "${FAKE_RC:-0}"
                """);
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>(List.of("bash", repoRoot().resolve("ops/70-daily-load.sh").toString()));
        cmd.addAll(List.of(args.length == 0 ? new String[] { "run" } : args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        e.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        e.put("FAKE", tmp.toString());
        e.put("HOME", tmp.toString());
        e.put("DAILY_DIR", daily.toString());
        e.put("TEXTFILE_DIR", textfile.toString());
        e.put("OPS53", tmp.resolve("ops53.sh").toString());
        e.put("UTC_HHMM", "2000");
        e.put("NOW_EPOCH", "1796068800");   // 2026-11-30 20:00 UTC — 마지막 배포 태그(11-29 01:14)에서 하루 넘게
        // [JA] 2026-11-30 20:00 UTC — 最後のデプロイタグ(11-29 01:14)から一日以上
        e.put("FAKE_SUMMARY", summary(0.0, 133.5));
        e.remove("PROM");
        e.remove("ALERTMANAGER");
        e.remove("RATE");
        e.putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private static Map<String, String> prod(String... extra) {
        Map<String, String> m = new HashMap<>(Map.of("FAKE_URL", "https://www.ysyproject.com"));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            m.put(extra[i], extra[i + 1]);
        }
        return m;
    }

    private String prom() throws IOException {
        return Files.readString(textfile.resolve("daily_load.prom"));
    }

    private List<String> runs() throws IOException {
        return Files.readAllLines(daily.resolve("runs.jsonl"));
    }

    @Test
    @DisplayName("🔴 운영 성공 — ops/53 daily 를 읽기 모드(PROD_READONLY · 클러스터 안 Job · 초당 20 · 손님 IP 흉내 · 묵음용 Alertmanager)로 · 그날 파일 · 지표")
    void productionRunCallsReadonlyAndRecords() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(prod());
        assertThat(r.code()).as(r.out()).isZero();
        String env = Files.readString(tmp.resolve("ops53.env"));
        assertThat(env).contains("args=daily", "PROD_READONLY=1", "RATE=20", "CLIENT_IPS=2000", "YES=1",
                "GATEWAY=https://gateway-server.ecommerce.svc.cluster.local:8000", "PROM=http://localhost:9090",
                "ALERTMANAGER=http://localhost:9093").containsPattern("K6=.*ops/tools/k6-job\\.sh");
        String day = Files.readString(daily.resolve("2026-11-30.json"));
        assertThat(day).contains("\"result\": \"ok\"", "\"requests\": 600", "\"p99_ms\": 133.5", "\"home\"", "\"suggest\"", "\"prod\": true");
        assertThat(prom()).contains("daily_load_last_run_timestamp_seconds{result=\"ok\"} 1796068800",
                "daily_load_last_outcome{result=\"ok\"} 1", "daily_load_p99_seconds{route=\"all\"} 0.133500",
                "daily_load_p99_seconds{route=\"home\"} 0.015000", "daily_load_p99_seconds{route=\"suggest\"} 0.007500",
                "daily_load_error_ratio 0.000000", "daily_load_requests_total 600")
                .as("0 건 종류(빠진 날)는 p99 0 으로 남기지 않는다").doesNotContain("filter_search");
        assertThat(day).doesNotContain("filter_search");
        assertThat(Files.readString(tmp.resolve("curl.log"))).as("점검 ② · ③ 은 운영 노드의 Alertmanager · Prometheus 에")
                .contains("http://localhost:9093/api/v2/alerts?active=true&silenced=false&inhibited=false")
                .contains("spring_cloud_gateway_requests_seconds_count{traffic!=\"synthetic\"}[10m]");
        assertThat(run(prod("RATE", "40")).out()).as("운영의 도착률은 고정").contains("20 固定");
    }

    @Test
    @DisplayName("🔴 실습 — PROD_READONLY 없이 · PROM · ALERTMANAGER 를 주지 않으면 ② · ③ 은 묻지 않는다 · textfile 이 없으면 지표만 건너뛴다")
    void labRunWithoutProdOnlyChecks() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("TEXTFILE_DIR", tmp.resolve("none").toString()));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(tmp.resolve("ops53.env"))).doesNotContain("PROD_READONLY").doesNotContain("PROM=").doesNotContain("ALERTMANAGER=");
        assertThat(tmp.resolve("curl.log")).doesNotExist();
        assertThat(r.out()).contains("指標は書かない");
        assertThat(Files.readString(daily.resolve("2026-11-30.json"))).contains("\"prod\": false");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {
        "⑤ 창 02:00 ~ 06:00;UTC_HHMM=0330;window:",
        "① ops/28 이 돈다;FAKE_DEPLOYING=1;deploy: ops/28 が回っている(PID 4242 · 2 分目)",
        "① 멈춘(Ctrl+Z) ops/28 — 정리 명령;FAKE_DEPLOYING=T;deploy: 止まった(Ctrl+Z) ops/28 — PID 4242 · 120 時間前に開始、片付け: kill -KILL -- -4242",
        "① 오래 도는 ops/28;FAKE_DEPLOYING=old;deploy: ops/28 が 4 時間回っている(PID 4242、3 時間超)",
        "① 배포 태그 30분 안;FAKE_TAGS=prod/20261130-1945-abc;deploy: デプロイタグが 15 分前",
        "① HPA 실험 중;FAKE_HPA=1;deploy: HPA 実験中",
        "① 롤아웃 중;FAKE_DEPLOYS=catalog-service|4|3|2|1|2\\n;deploy: 準備ができていない",
        "② 울리는 경보;FAKE_ALERTS=[{\"labels\":{\"alertname\":\"ServiceDown\",\"severity\":\"critical\"}}];alerts: 鳴っている警報 — ServiceDown",
        "② Alertmanager 에 못 닿음;FAKE_AM_FAIL=1;alerts: Alertmanager",
        "③ 손님이 많다;FAKE_GW_RPS=7.5;customers: 直近 10 分のゲートウェイ要求 毎秒 7.5",
        "③ Prometheus 에 못 닿음;FAKE_PROM_FAIL=1;customers: Prometheus",
    })
    @DisplayName("🔴 시작 전 점검 — 하나라도 걸리면 ops/53 을 부르지 않고 '건너뜀' + 까닭 · 성공 시각과 숫자는 앞 값 그대로(실패가 아니다)")
    void eachPrecheckSkipsWithReason(String name, String setting, String reason) throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run first = run(prod("NOW_EPOCH", "1795982400"));   // 하루 전 성공
        // [JA] 一日前の成功
        assertThat(first.code()).as(first.out()).isZero();
        Files.delete(tmp.resolve("ops53.calls"));
        String[] kv = setting.split("=", 2);
        Run r = run(prod(kv[0], kv[1].replace("\\n", "\n")));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("スキップ — " + reason);
        assertThat(tmp.resolve("ops53.calls")).as("점검에 걸리면 부하를 걸지 않는다").doesNotExist();
        assertThat(runs().get(1)).contains("\"result\": \"skipped\"", reason);
        assertThat(prom()).contains("daily_load_last_run_timestamp_seconds{result=\"ok\"} 1795982400",
                "daily_load_last_run_timestamp_seconds{result=\"skipped\"} 1796068800", "daily_load_last_outcome{result=\"skipped\"} 1",
                "daily_load_p99_seconds{route=\"all\"} 0.133500", "daily_load_requests_total 600");
    }

    @Test
    @DisplayName("🔴 ② 는 info · Watchdog 은 보지 않는다 · ① 의 옛 태그 · 다 준비된 Deployment 는 막지 않는다")
    void harmlessStateDoesNotSkip() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(prod("FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"Watchdog\"}},{\"labels\":{\"alertname\":\"DiskInfo\",\"severity\":\"info\"}}]",
                "FAKE_DEPLOYS", "frontend|5|5|2|2|2\\nmongodb|1|1|0||\\n"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("点検五つ合格");
        assertThat(tmp.resolve("ops53.calls")).exists();
    }

    @Test
    @DisplayName("🔴 ② 14일 예산 절반(SloErrorBudgetHalfSpent)은 막지 않는다 · 다 쓴 것(Exhausted)은 막는다 — 2026-11-29 첫 실행이 절반 경보로 건너뜀")
    void budgetHalfSpentDoesNotSkipButExhaustedDoes() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run half = run(prod("FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"SloErrorBudgetHalfSpent\",\"severity\":\"warning\"}}]"));
        assertThat(half.code()).as(half.out()).isZero();
        assertThat(half.out()).contains("点検五つ合格");
        assertThat(tmp.resolve("ops53.calls")).exists();
        Files.delete(tmp.resolve("ops53.calls"));
        Run spent = run(prod("NOW_EPOCH", "1795982400",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"SloErrorBudgetExhausted\",\"severity\":\"critical\"}}]"));
        assertThat(spent.out()).contains("鳴っている警報 — SloErrorBudgetExhausted");
        assertThat(tmp.resolve("ops53.calls")).doesNotExist();
    }

    @Test
    @DisplayName("🔴 ② 이 시험 자신의 경보(DailyLoadAborted · Regression · Missing)는 막지 않는다 — 2026-12-01 멈춘 다음 손 실행이 자기 경보로 건너뜀, 다른 경보는 그대로 막는다")
    void ownDailyLoadAlertsDoNotSkip() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run own = run(prod("FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"DailyLoadAborted\",\"severity\":\"warning\"}},"
                + "{\"labels\":{\"alertname\":\"DailyLoadRegression\",\"severity\":\"warning\"}}]"));
        assertThat(own.code()).as(own.out()).isZero();
        assertThat(own.out()).contains("点検五つ合格");
        assertThat(tmp.resolve("ops53.calls")).exists();
        Files.delete(tmp.resolve("ops53.calls"));
        Run other = run(prod("NOW_EPOCH", "1795982400",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"DailyLoadAborted\",\"severity\":\"warning\"}},"
                + "{\"labels\":{\"alertname\":\"HighP99Latency\",\"severity\":\"warning\"}}]"));
        assertThat(other.out()).contains("鳴っている警報 — HighP99Latency").doesNotContain("DailyLoadAborted");
        assertThat(tmp.resolve("ops53.calls")).doesNotExist();
        // 여정이 돌지 않았다는 경보도 막지 않는다 — 두 시험이 서로를 막아 풀리지 않는 것을 피한다
        // [JA] 旅が動いていないというアラートでも止まらない — 二つの試験が互いを止め合うのを避ける
        Run journey = run(prod("NOW_EPOCH", "1796068800",
                "FAKE_ALERTS", "[{\"labels\":{\"alertname\":\"SyntheticJourneyMissing\",\"severity\":\"warning\"}}]"));
        assertThat(journey.out()).contains("点検五つ合格");
        assertThat(tmp.resolve("ops53.calls")).exists();
    }

    @Test
    @DisplayName("🔴 멈춤(k6 99) — 까닭(오류율 · p99) · 지표의 숫자는 마지막 성공 값 그대로 · 두 번 이어지면 다음은 건너뜀 · ack 뒤 다시")
    void twoAbortsHoldUntilAck() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        assertThat(run(prod("NOW_EPOCH", "1795896000")).code()).isZero();
        Run a1 = run(prod("NOW_EPOCH", "1795982400", "FAKE_RC", "99", "FAKE_SUMMARY", summary(0.02, 2500)));
        assertThat(a1.code()).as("멈춤은 서비스 실패 — 타이머 상태에 보이게").isEqualTo(1);
        assertThat(a1.out()).contains("aborted", "エラー率 2.00% ≥ 1%", "p99 2500ms ≥ 2000ms");
        assertThat(prom()).contains("daily_load_last_outcome{result=\"aborted\"} 1", "daily_load_p99_seconds{route=\"all\"} 0.133500",
                "daily_load_last_run_timestamp_seconds{result=\"ok\"} 1795896000");
        run(prod("NOW_EPOCH", "1796068800", "FAKE_RC", "99", "FAKE_SUMMARY", summary(0.0, 2100)));
        Files.delete(tmp.resolve("ops53.calls"));
        Run held = run(prod("NOW_EPOCH", "1796155200"));
        assertThat(held.out()).contains("スキップ — aborts: 直前 2 回が中断");
        assertThat(tmp.resolve("ops53.calls")).doesNotExist();
        assertThat(run(prod(), "ack").code()).isZero();
        Run again = run(prod("NOW_EPOCH", "1796241600"));
        assertThat(again.code()).as(again.out()).isZero();
        assertThat(tmp.resolve("ops53.calls")).exists();
        assertThat(prom()).contains("daily_load_last_outcome{result=\"ok\"} 1").doesNotContain("result=\"aborted\"} 1\n");
    }

    @Test
    @DisplayName("🔴 ops/53 이 시작 전에 멈추면(폴더 없음 · 0 · 99 밖) failed — 요약 없는 '성공' 은 없다")
    void toolFailureIsFailed() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(prod("FAKE_RC", "1", "FAKE_NO_DIR", "1"));
        assertThat(r.code()).isEqualTo(1);
        assertThat(runs().get(0)).contains("\"result\": \"failed\"", "ops/53 が 1 で終わった");
        Run noSummary = run(prod("FAKE_NO_DIR", "1", "NOW_EPOCH", "1796155200"));
        assertThat(runs().get(1)).as(noSummary.out()).contains("\"result\": \"failed\"", "要約(summary.json)がない");
        assertThat(prom()).contains("daily_load_last_outcome{result=\"failed\"} 1").doesNotContain("result=\"ok\"");
    }

    @Test
    @DisplayName("🔴 같은 날 건너뜀은 그날의 실행 결과를 덮지 않는다(runs.jsonl 에는 둘 다)")
    void skipDoesNotOverwriteTheDay() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        assertThat(run(prod()).code()).isZero();
        run(prod("UTC_HHMM", "0300", "NOW_EPOCH", "1796070000"));
        assertThat(Files.readString(daily.resolve("2026-11-30.json"))).contains("\"result\": \"ok\"");
        assertThat(runs()).hasSize(2);
    }

    @Test
    @DisplayName("🔴 timer — 매일 20:00 UTC 사용자 타이머 · 서비스는 이 저장소의 ops/70 run · kubeconfig 없으면 거절 · 운영은 지표 파일에 쓸 수 있어야")
    void timerInstallsDailyUnit() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path units = tmp.resolve("units");
        assertThat(run(prod("SYSTEMD_USER_DIR", units.toString(), "KUBECONFIG", tmp.resolve("missing").toString()), "timer").out())
                .contains("kubeconfig");
        Path kc = Files.writeString(tmp.resolve("kubeconfig"), "apiVersion: v1\n");
        Run r = run(prod("SYSTEMD_USER_DIR", units.toString(), "KUBECONFIG", kc.toString()), "timer");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(units.resolve("daily-load.timer"))).contains("OnCalendar=*-*-* 20:00:00 UTC", "Persistent=false");
        assertThat(Files.readString(units.resolve("daily-load.service")))
                .contains("ExecStart=" + repoRoot().resolve("ops/70-daily-load.sh") + " run", "Environment=KUBECONFIG=" + kc,
                        "Environment=TEXTFILE_DIR=" + textfile, "TimeoutStartSec=1800");
        assertThat(Files.readString(tmp.resolve("systemctl.log"))).contains("systemctl --user enable --now daily-load.timer", "loginctl enable-linger");

        Run noDir = run(prod("SYSTEMD_USER_DIR", units.toString(), "KUBECONFIG", kc.toString(), "TEXTFILE_DIR", tmp.resolve("x").toString()), "timer");
        assertThat(noDir.code()).isNotZero();
        assertThat(noDir.out()).contains("textfile ディレクトリ");
    }
}
