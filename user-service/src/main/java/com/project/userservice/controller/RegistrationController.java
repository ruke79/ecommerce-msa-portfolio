package com.project.userservice.controller;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.ModelMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.project.userservice.security.util.VerificationResult;
import com.project.userservice.service.UserService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Controller
@RequiredArgsConstructor
public class RegistrationController {

     
      
    private final UserService userService;
         

    @Value("${frontend.url}")
    private String frontendUrl;


    /**
     * 메일의 확인 링크가 도착하는 곳.
     *
     * <p>확인 실패는 계정을 지울 이유가 되지 않는다 — 만료된 링크 · 메일 스캐너나 브라우저 프리페치가 대신 연 링크도
     * 이 경로를 탄다. 계정은 <b>미인증 상태로 두고</b> 재발송을
     * 안내한다. 미인증 계정 정리가 필요하면 별도 배치가 할 일이다.
     *
     * <p>이미 인증된 계정으로 다시 들어와도 성공으로 처리한다(멱등). 사용자가 링크를 두 번
     * 누르거나 메일 클라이언트가 미리 열어 보는 일은 흔한데, 그때 오류를 띄우면 멀쩡히
     * 가입한 사람이 실패한 줄 안다.
     *
     * <p>[JA] メールの確認リンクが届く先。
     * 🐛 <b>以前は確認に失敗するとアカウントを削除していた。</b>{@code userService.deleteUser(...)} が失敗経路にそのままあった。問題は幾重にもあった:
     * トークンの有効期限が 3 分だったので(VerificationToken 参照)<b>ほとんどのユーザーが</b>リンクを押した時点で既に期限切れで、
     * その結果<b>登録したアカウントが削除された。</b>ユーザーは最初から登録し直さなければならなかった。
     * 失敗時 {@code validateAndGetUser} は user の位置に {@code null} を入れていたので {@code deleteUser(null)} が呼ばれた。
     * その中でパスワード再設定トークンを {@code orElseThrow} で取り出そうとして例外になり<b>500 で終わった</b>。アカウントが消えなかったのは
     * ひとえにその二つ目のバグのおかげだった。
     * メールスキャナやブラウザのプリフェッチがリンクを代わりに開いても同じ経路を通った。
     * 確認失敗はアカウントを消す理由にならない。アカウントは<b>未認証のまま残し</b>再送を案内する。
     * 未認証アカウントの整理が必要なら別のバッチの仕事だ。
     * 既に認証済みのアカウントで再び来ても成功として扱う(冪等)。ユーザーがリンクを二回押したりメールクライアントが
     * 先に開いたりするのはよくあることで、そのときエラーを出すとまともに登録した人が失敗したと思い込む。
     */
    // 메일 링크는 {공개 주소}/user-service/registrationConfirm — 게이트웨이(user-service-public)가 /user-service 를 떼어 /registrationConfirm
    // 으로 보낸다(RouteMatchingTest). 옛 경로도 받는다(클러스터 안에서 직접 부르는 경우).
    // [JA] メールのリンクはゲートウェイが /user-service を外して /registrationConfirm で届く。旧経路も受ける。
    @GetMapping({"/registrationConfirm", "/user-service/registrationConfirm"})
    public ModelAndView confirmRegistration(final HttpServletRequest request, final ModelMap model, @RequestParam("token") final String token) throws JsonProcessingException {

        VerificationResult result = userService.validateAndGetUser(token);

        if ("valid".equals(result.getStatus())) {
            userService.registerConfirmed(result.getUser());
            log.info("Account verified: userId={}", result.getUser().getUserId());

            return new ModelAndView("redirect:" + frontendUrl + "/signin?verified=1", model);
        }

        // ⚠️ 토큰 값은 로그에 남기지 않는다 — 계정을 활성화할 수 있는 자격증명이다.
        // [JA] ⚠️ トークンの値はログに残さない — アカウントを有効化できる資格情報だ。
        log.warn("Account verification failed: status={}", result.getStatus());

        // 계정은 그대로 둔다. 프론트가 재발송 화면을 띄울 수 있도록 상태만 넘긴다.
        // [JA] アカウントはそのまま残す。フロントが再送画面を出せるよう状態だけを渡す。
        String reason = "expired".equals(result.getStatus()) ? "expired" : "invalid";
        return new ModelAndView(
                "redirect:" + frontendUrl + "/verification-failed?reason=" + reason, model);
    }
}
