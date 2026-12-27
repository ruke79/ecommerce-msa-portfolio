package com.project.userservice.controller;

import com.project.common.audit.AdminAudited;
import com.project.common.exception.ClientMessage;
 

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import com.project.common.constants.StatusMessages;


import com.project.userservice.dto.UserProfileDto;

import com.project.userservice.model.User;


import com.project.userservice.service.UserService;

import lombok.RequiredArgsConstructor;

import lombok.extern.slf4j.Slf4j;


import java.util.List;


@Slf4j
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ROLE_ADMIN')")
public class AdminController {

    private final UserService userService;

    
    @GetMapping("/getusers")
    public ResponseEntity<List<com.project.userservice.dto.UserProfileDto>> getAllUsers() {
        // 🔒 엔티티(User)를 그대로 내보내지 않는다(docs/70) — 모든 사용자의 2FA 비밀(TOTP)이 응답에 실려, 관리자 화면 ·
        //    관리자 토큰 하나가 새면 전원의 2단계 인증이 무력화된다. 응답용 DTO 로만.
        //    [JA] エンティティをそのまま返さない — 全ユーザーの 2FA 秘密が応答に載ってしまう。DTO だけで。
        return new ResponseEntity<>(userService.getAllUserProfiles(), HttpStatus.OK);
    }

    @PutMapping("/update-role")
    @AdminAudited(action = "USER_ROLE", recentLogin = true, target = "#userId", detail = "#roleName")
    public ResponseEntity<String> updateUserRole(@RequestParam String userId,
            @RequestParam String roleName) {
        userService.updateUserRole(Long.parseLong(userId), roleName);
        return ResponseEntity.ok(StatusMessages.USER_ROLE_UPDATED);
    }

    @GetMapping("/user/{id}")
    public ResponseEntity<UserProfileDto> getUser(@PathVariable String id) {
        return new ResponseEntity<>(userService.getUserProfileById(Long.parseLong(id)),
                HttpStatus.OK);
    }

    @PutMapping("/update-lock-status")
    @AdminAudited(action = "USER_LOCK", target = "#userId", detail = "'lock=' + #lock")
    public ResponseEntity<String> updateAccountLockStatus(@RequestParam String userId,
            @RequestParam boolean lock) {
        userService.updateAccountLockStatus(Long.parseLong(userId), lock);
        return ResponseEntity.ok(StatusMessages.ACCOUNT_LOCK_STATUS_UPDATED);
    }

    /** 역할 목록 — 이름과 id 만(id 는 문자열, 브라우저의 숫자 정밀도). */
    // [JA] ロール一覧 — 名前と id だけ(id は文字列、ブラウザの数値精度のため)。
    record RoleView(String roleId, String roleName) {
    }

    /**
     * 응답은 DTO 로만 — {@code Role} 엔티티를 그대로 돌려주면 {@code Role.users}({@code @JsonManagedReference})를 따라 Jackson 이
     * <b>모든 사용자</b>(이메일 · 등급 · 주소 · 전화번호까지 지연 로딩으로)를 직렬화한다(TotpSecretExposureTest 가 Role 도 본다).
     */
    // [JA] DTO だけで返す — Role エンティティだと Role.users 経由で全ユーザー(メール · 住所 · 電話番号まで)を直列化してしまう。
    @GetMapping("/roles")
    List<RoleView> getAllRoles() {
        return userService.getAllRoles().stream()
                .map(r -> new RoleView(String.valueOf(r.getRoleId()), r.getRoleName().name()))
                .toList();
    }

    @PutMapping("/update-expiry-status")
    @AdminAudited(action = "USER_EXPIRY", target = "#userId", detail = "'expire=' + #expire")
    public ResponseEntity<String> updateAccountExpiryStatus(@RequestParam String userId,
            @RequestParam boolean expire) {
        userService.updateAccountExpiryStatus(Long.parseLong(userId), expire);
        return ResponseEntity.ok(StatusMessages.ACCOUNT_EXPIRY_STATUS_UPDATED);
    }

    @PutMapping("/update-enabled-status")
    @AdminAudited(action = "USER_ENABLED", target = "#userId", detail = "'enabled=' + #enabled")
    public ResponseEntity<String> updateAccountEnabledStatus(@RequestParam String userId,
            @RequestParam boolean enabled) {
        userService.updateAccountEnabledStatus(Long.parseLong(userId), enabled);
        return ResponseEntity.ok(StatusMessages.ACCOUNT_ENABLE_STATUS_UPDATED);
    }

    @PutMapping("/update-credentials-expiry-status")
    @AdminAudited(action = "USER_CREDENTIALS_EXPIRY", target = "#userId", detail = "'expire=' + #expire")
    public ResponseEntity<String> updateCredentialsExpiryStatus(@RequestParam String userId,
            @RequestParam boolean expire) {
        userService.updateCredentialsExpiryStatus(Long.parseLong(userId), expire);
        return ResponseEntity.ok(StatusMessages.CREDENTIALS_EXPIRY_STATUS_UPDATED);
    }

    /** 관리자가 정하는 새 비밀번호 — 본문으로만 받는다. */
    // [JA] 管理者が決める新しいパスワード — 本文でだけ受け取る。
    record AdminPasswordRequest(@jakarta.validation.constraints.NotBlank String password) {
    }

    /**
     * 🔒 비밀번호는 <b>본문</b>으로만 — 쿼리스트링으로 받으면 접근 로그 · 프록시 로그에 평문이 남을 수 있다. 바꾸면 그 사용자의 모든 로그인을 끊는다(UserServiceImpl.updatePassword).
     */
    // [JA] パスワードは本文でのみ受ける — クエリ文字列だとアクセスログに残り得る。
    @PutMapping("/update-password")
    @AdminAudited(action = "USER_PASSWORD", recentLogin = true, target = "#userId")
    public ResponseEntity<String> updatePassword(@RequestParam String userId,
            @jakarta.validation.Valid @RequestBody AdminPasswordRequest request) {
        String password = request.password();
        try {
            userService.updatePassword(Long.parseLong(userId), password);
            return ResponseEntity.ok(StatusMessages.PASSWORD_UPDATED);
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ClientMessage.of(e));
        }
    }
}
