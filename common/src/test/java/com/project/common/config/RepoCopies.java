package com.project.common.config;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * 저장소 트리를 훑는 가드가 빼야 하는 사본 — Gradle {@code build/} · Eclipse {@code bin/} · 숨은 디렉터리(작업 트리 사본 · IDE 캐시).
 *
 * <p>옛 사본이 지금 규칙을 어기면 실제 결함이 없는데 가드가 운다(2026-11-20 개발 PC — 여섯 가드가 한꺼번에, 결함 0).
 * CI 에는 그 디렉터리가 없어 개발 PC 에서만 터진다. 판정은 <b>저장소 안 경로</b>로만 한다 — 저장소 자체가
 * 숨은 디렉터리 아래에 있어도(작업 트리 사본 안에서 시험을 돌릴 때) 모든 파일이 빠지지 않게.
 * {@code .github/} 는 사본이 아니라 원본이다(워크플로를 읽는 가드가 있다). 숨은 <b>파일</b>({@code .sops.yaml})도 원본이다.
 *
 * <p>[JA] リポジトリを走査するガードが除くべきコピー — build · bin · 隠しディレクトリ(作業ツリーのコピー · IDE のキャッシュ)。
 * 判定はリポジトリ内の相対パスだけで行う。{@code .github/} と隠しファイルは原本。
 */
public final class RepoCopies {

    /** 숨은 디렉터리 조각 — {@code /.이름/}. [JA] 隠しディレクトリの区切り */
    private static final Pattern HIDDEN_DIR = Pattern.compile("/\\.(?!github/)[^/]+/");

    private RepoCopies() {
    }

    /** {@code file} 이 {@code root} 아래의 사본 디렉터리 안인가. [JA] file が root 配下のコピーの中にあるか */
    public static boolean isCopy(Path root, Path file) {
        Path abs = file.toAbsolutePath().normalize();
        Path base = root.toAbsolutePath().normalize();
        String s = "/" + (abs.startsWith(base) ? base.relativize(abs) : abs).toString().replace('\\', '/');
        return s.contains("/build/") || s.contains("/bin/") || HIDDEN_DIR.matcher(s).find();
    }
}
