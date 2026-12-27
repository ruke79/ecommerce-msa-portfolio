package com.project.userservice.controller;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.project.common.exception.ClientMessage;

import java.io.IOException;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.project.common.constants.StatusMessages;
import com.project.common.response.MessageResponse;
import com.project.userservice.dto.AddressDto;
import com.project.userservice.dto.UserProfileDto;
import com.project.userservice.model.User;
import com.project.userservice.security.request.AddressRequest;
import com.project.userservice.security.request.PasswordRequest;
import com.project.userservice.security.request.ProfileUpdateRequest;
import com.project.userservice.security.service.UserDetailsImpl;
import com.project.common.util.FileUtil;
import com.project.userservice.service.AddressService;
import com.project.userservice.service.ImageService;
import com.project.userservice.service.impl.UserServiceImpl;

import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.RequestPart;
import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/user/profile")
public class UserController {

    private final UserServiceImpl userService;

    /** 비밀번호를 바꾸면 다른 기기는 끊고 이 기기는 새 로그인으로 이어 준다(docs/68 §14). */
    // [JA] パスワードを変えたら他の端末は切り、この端末は新しいログインとしてつなぐ(docs/68 §14)。
    private final com.project.userservice.service.RefreshTokenService refreshTokenService;
    private final com.project.userservice.security.jwt.JwtUtils jwtUtils;

    private final AddressService addressService;

    private final ImageService imageService;

    
    // ── 내 프로필 ────────────────────────────────────────────────────────────
    //
    // 화면은 프로필(name · image)을 여기서 읽는다 — JWT 페이로드(util/jwtUser.js)에는 그 값이 없다.
    // [JA] ── 自分のプロフィール ── 画面はプロフィール(name · image)をここで読む — JWT ペイロード(util/jwtUser.js)にはその値がない。

    /** 내 프로필. 신원은 게이트웨이가 검증한 토큰이 정한다. */
    // [JA] 自分のプロフィール。身元はゲートウェイが検証したトークンが決める。
    @Operation(summary = "自分のプロフィール")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = UserProfileDto.class)))
    @ApiResponse(responseCode = "404", description = "アカウントがない")
    @GetMapping("/me")
    ResponseEntity<?> getMyProfile(@AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        try {
            return ResponseEntity.ok(userService.getMyProfile(userDetails.getUsername()));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    // ── 로그인 기기 ──────────────────────────────────────────────────────
    //
    // 보안 알림("새로운 기기에서 로그인되었습니다")을 받은 사용자가 갈 곳이다. 알림만 있고
    // 확인할 화면이 없으면 "본인이 아니면 비밀번호를 바꾸세요" 밖에 할 수 있는 일이 없다.
    // [JA] ── ログイン端末 ──
    //      セキュリティ通知(「新しい端末でログインしました」)を受けたユーザーが行く先である。通知だけあって
    //      確認する画面がなければ「本人でなければパスワードを変えてください」以外にできることがない。

    /**
     * 내가 로그인한 적 있는 기기들.
     *
     * <p>🔒 신원은 게이트웨이가 검증한 토큰이 정한다. 사용자 id 를 파라미터로 받으면
     * 남의 기기 목록을 볼 수 있다 — 이 저장소가 여러 번 겪은 형태다.
     *
     * <p>[JA] 自分がログインしたことのある端末。
     * 🔒 身元はゲートウェイが検証したトークンが決める。ユーザー id をパラメータで受け取ると
     * 他人の端末一覧が見えてしまう — このリポジトリが何度も経験した形だ。
     */
    @Operation(summary = "ログインした機器の一覧")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = com.project.userservice.dto.DeviceDto.class))))
    @ApiResponse(responseCode = "404", description = "アカウントがない")
    @GetMapping("/devices")
    ResponseEntity<?> myDevices(@AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        try {
            return ResponseEntity.ok(userService.myDevices(userDetails.getUsername()));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 내 등급과 그 근거.
     *
     * <p>🔒 본인 것만 본다 — 신원은 게이트웨이가 검증한 토큰에서만 온다. 등급은 그 사람의
     * <b>소비 규모</b>를 그대로 드러내는 값이라 남이 보면 안 된다.
     *
     * <p>화면 설계는 {@link com.project.userservice.dto.TierStatusDto} 주석에 적었다 —
     * 요점은 <b>"다음 등급까지 얼마"를 주지 않는다</b>는 것이다.
     *
     * <p>[JA] 自分の等級とその根拠。
     * 🔒 本人のものだけを見る — 身元はゲートウェイが検証したトークンからだけ来る。等級はその人の
     * <b>消費規模</b>をそのまま表す値なので他人に見えてはならない。
     * 画面設計は {@link com.project.userservice.dto.TierStatusDto} のコメントに書いた —
     * 要点は<b>「次の等級まであといくら」を出さない</b>ことだ。
     */
    @Operation(summary = "会員ランク")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.userservice.dto.TierStatusDto.class)))
    @ApiResponse(responseCode = "404", description = "アカウントがない")
    @GetMapping("/tier")
    ResponseEntity<?> myTier(@AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        try {
            return ResponseEntity.ok(userService.myTier(userDetails.getUsername()));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 기기 기억을 지운다.
     *
     * <p>⚠️ <b>세션을 끊지는 않는다.</b> 그 기기에 로그인된 상태가 있으면 그대로 남는다 —
     * 이 동작의 뜻은 "다음에 그 기기에서 로그인하면 새 기기로 보고 알린다" 뿐이다.
     * 화면 문구도 그렇게 적어야 한다. "로그아웃시킨다"로 읽히면 사용자는 조치를 했다고
     * 믿고 더 이상 아무것도 하지 않는다 — 진짜로 필요한 것은 비밀번호 변경이다.
     *
     * <p>[JA] 端末の記憶を消す。
     * ⚠️ <b>セッションは切らない。</b>その端末にログイン状態があればそのまま残る —
     * この動作の意味は「次にその端末でログインしたら新しい端末とみなして通知する」だけだ。
     * 画面の文言もそう書くべきだ。「ログアウトさせる」と読まれるとユーザーは対処したと信じて
     * それ以上何もしない — 本当に必要なのはパスワード変更だ。
     */
    @Operation(summary = "機器を一覧から消す",
            description = "次にその機器でログインすると、新しい機器として扱う。その機器のログインは切れない(切るには /sessions/revoke-all)。")
    @ApiResponse(responseCode = "204", description = "OK", content = @Content)
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の機器")
    @DeleteMapping("/devices/{deviceId}")
    ResponseEntity<?> forgetDevice(@PathVariable("deviceId") Long deviceId,
            @AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        // 남의 기기면 404 다 — 403 을 주면 "그 번호의 기기는 존재한다"가 새어 나간다.
        // [JA] 他人の端末なら 404 — 403 を返すと「その番号の端末は存在する」が漏れる。
        return userService.forgetDevice(userDetails.getUsername(), deviceId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new MessageResponse("기기를 찾을 수 없습니다."));
    }

    /** 표시 이름 변경. 이메일·로그인 id 는 바꾸지 않는다(UserServiceImpl 주석 참조). */
    // [JA] 表示名の変更。メール・ログイン id は変えない(UserServiceImpl のコメント参照)。
    @Operation(summary = "名前を変える")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = UserProfileDto.class)))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @ApiResponse(responseCode = "404", description = "アカウントがない")
    @PutMapping("/me")
    ResponseEntity<?> updateMyProfile(@Valid @RequestBody ProfileUpdateRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        try {
            return ResponseEntity.ok(
                    userService.updateMyProfile(userDetails.getUsername(), request.getName()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 프로필 이미지 업로드.
     *
     * <p>키에 {@code images/} 접두사를 붙인다. 버킷의 공개 읽기 정책이
     * {@code arn:aws:s3:::<버킷>/images/*} 에만 걸려 있어서(ImageService 주석), 접두사
     * 없이 올리면 <b>업로드는 성공하는데 브라우저에서 403</b> 이 된다.
     *
     * <p>{@code FileUtil.getFilePath} 가 확장자를 검사한다 — 허용 목록에 없는 형식이면
     * 던진다. 업로드 경로에서 파일 형식을 믿으면 안 되기 때문이다.
     *
     * <p>[JA] プロフィール画像のアップロード。
     * キーに {@code images/} 接頭辞を付ける。バケットの公開読み取りポリシーが {@code arn:aws:s3:::<バケット>/images/*} にだけ
     * かかっているので(ImageService のコメント)、接頭辞なしで上げると<b>アップロードは成功するのにブラウザでは 403</b> になる。
     * {@code FileUtil.getFilePath} が拡張子を検査する — 許可リストにない形式なら投げる。アップロード経路ではファイル形式を信じてはならないからだ。
     */
    @Operation(summary = "プロフィール画像を変える",
            description = "multipart の image。5MB まで。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = UserProfileDto.class)))
    @ApiResponse(responseCode = "400", description = "画像がない、大きすぎる、または使えない形式")
    @ApiResponse(responseCode = "502", description = "画像を保存できなかった(やり直せる)")
    @PostMapping("/me/image")
    ResponseEntity<?> uploadMyProfileImage(@RequestPart("image") MultipartFile image,
            @AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        if (image == null || image.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("이미지를 선택해 주세요."));
        }
        if (image.getSize() > MAX_PROFILE_IMAGE_BYTES) {
            // 톰캣의 multipart 상한에 걸리면 메시지가 스택트레이스로 나간다. 먼저 막는다.
            // [JA] Tomcat の multipart 上限に引っかかるとメッセージがスタックトレースとして出る。先に止める。
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("이미지는 5MB까지 올릴 수 있습니다."));
        }

        try {
            // 접두사를 명시한다. FileUtil 의 기본값은 "image"(단수)라 정책과 어긋난다.
            // [JA] 接頭辞を明示する。FileUtil の既定値は "image"(単数)でポリシーと食い違う。
            String path = FileUtil.getFilePath(
                    image, "profile/" + FileUtil.getRandomFilename(), "images");
            String url = imageService.upload(image, path);

            return ResponseEntity.ok(
                    userService.updateMyProfileImage(userDetails.getUsername(), url));

        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(new MessageResponse("이미지를 저장하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        } catch (RuntimeException e) {
            // 확장자 검사 실패(FileUtil) 등.
            // [JA] 拡張子検査の失敗(FileUtil)など。
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /** 프로필 이미지 삭제 — 기본 아바타(이니셜)로 돌아간다. */
    // [JA] プロフィール画像の削除 — 既定のアバター(イニシャル)に戻る。
    @Operation(summary = "プロフィール画像を消す")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = UserProfileDto.class)))
    @DeleteMapping("/me/image")
    ResponseEntity<?> deleteMyProfileImage(@AuthenticationPrincipal UserDetails userDetails) {
        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }
        // S3 객체는 지우지 않는다. 같은 URL 을 다른 곳에서 참조하고 있을 수 있고(과거
        // 리뷰 등), 정리는 별도 배치의 일이다. 프로필에서 참조만 끊는다.
        // [JA] S3 オブジェクトは消さない。同じ URL を別の場所で参照しているかもしれず(過去の
        //      レビューなど)、整理は別のバッチの仕事だ。プロフィールからの参照だけを切る。
        return ResponseEntity.ok(userService.updateMyProfileImage(userDetails.getUsername(), null));
    }

    /** 프로필 이미지 최대 크기. */
    // [JA] プロフィール画像の最大サイズ。
    static final long MAX_PROFILE_IMAGE_BYTES = 5L * 1024 * 1024;

    @Operation(summary = "配送先一覧")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = AddressDto.class))))
    @ApiResponse(responseCode = "400", description = "一時的に読めない")
    @GetMapping("/address")
    ResponseEntity<?> getUserAddresses(@AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {

            try {
                                
                List<AddressDto> repsonse = addressService.getShipAddresses(userDetails.getUsername());

                return new ResponseEntity<>(repsonse, HttpStatus.OK);
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(StatusMessages.GET_USERINFO_FAILED));
            }
        } else {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(StatusMessages.USER_NOT_FOUND);
        }

    }

    @Operation(summary = "配送先を追加")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = AddressDto.class)))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @PostMapping("/save_address")
    ResponseEntity<?> saveShippingAddress(@jakarta.validation.Valid @RequestBody AddressRequest request,
    @AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {
            String username = userDetails.getUsername();

            try {
                AddressDto response = addressService.saveShippingAddress(request, username);

                return new ResponseEntity<>(response, HttpStatus.OK);
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(ClientMessage.of(e)));
            }
        } else {
            return new ResponseEntity<>(StatusMessages.USER_NOT_FOUND, HttpStatus.UNAUTHORIZED);
        }
    }

    /**
     * 기본 배송지로 정한다. 상태를 바꾸므로 화면은 PUT 으로 부른다 — 배포 중인 옛 화면을 위해 GET 도 한동안 받는다.
     * 없거나 남의 주소면 404.
     *
     * <p>[JA] 既定の配送先にする。状態を変えるので画面は PUT で呼ぶ — デプロイ中の古い画面のため GET もしばらく受ける。
     * 存在しないか他人の住所なら 404。
     */
    @Operation(summary = "既定の配送先にする",
            description = "PUT を使う。GET は古い画面のために残してある。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.userservice.dto.AddressDto.class)))
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の配送先")
    @org.springframework.web.bind.annotation.RequestMapping(value = "/select/{addressId}",
            method = {org.springframework.web.bind.annotation.RequestMethod.PUT,
                    org.springframework.web.bind.annotation.RequestMethod.GET})
    ResponseEntity<?> selectShippingAddress(@PathVariable("addressId") String addressId,
    @AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {

            String username = userDetails.getUsername();

            try {
                return new ResponseEntity<>(addressService.selectShipAddress(username, addressId), HttpStatus.OK);
            } catch (java.util.NoSuchElementException e) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new MessageResponse(ClientMessage.of(e)));
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(ClientMessage.of(e)));
            }
        } else {
            return new ResponseEntity<>(StatusMessages.USER_NOT_FOUND, HttpStatus.UNAUTHORIZED);
        }
    }

    /** 배송지 수정. 본인 것만 — 없거나 남의 것이면 404, 잘못된 id 면 400. 기본 배송지 여부는 바뀌지 않는다. */
    // [JA] 配送先の修正。本人のものだけ — ない · 他人のものなら 404、不正な id なら 400。既定の配送先かどうかは変わらない。
    @Operation(summary = "配送先を変更",
            description = "既定の配送先かどうかは変わらない。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = AddressDto.class)))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の配送先")
    @PutMapping("/address/{addressId}")
    ResponseEntity<?> updateShippingAddress(@PathVariable("addressId") String addressId,
            @jakarta.validation.Valid @RequestBody AddressRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {

        if (null == userDetails) {
            return new ResponseEntity<>(StatusMessages.USER_NOT_FOUND, HttpStatus.UNAUTHORIZED);
        }
        try {
            return ResponseEntity.ok(addressService.updateShippingAddress(
                    userDetails.getUsername(), addressId, request.getAddress()));
        } catch (java.util.NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new MessageResponse(ClientMessage.of(e)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    @Operation(summary = "配送先を削除")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content)
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の配送先")
    @DeleteMapping("/delete/{addressId}")
    ResponseEntity<?> deleteShippingAddresses(@PathVariable("addressId") String addressId,
    @AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {
            try {
                String username = userDetails.getUsername();
                addressService.deleteShippingAddress(username, addressId);            
                return ResponseEntity.status(HttpStatus.OK).build();
            } catch (java.util.NoSuchElementException e) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new MessageResponse(ClientMessage.of(e)));
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(ClientMessage.of(e)));
            }
        } else {
            return new ResponseEntity<>(StatusMessages.USER_NOT_FOUND, HttpStatus.UNAUTHORIZED);
        }
    }


    @Operation(summary = "既定の決済手段を読む",
            description = "username · email · image · defaultPaymentMethod だけを埋めて返す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = UserProfileDto.class)))
    @ApiResponse(responseCode = "400", description = "読めなかった")
    @GetMapping("/payment")
    ResponseEntity<?> getUserInfoWithPayment(@AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {

            try {

                User user = userService.findByUsername(userDetails.getUsername());

                UserProfileDto repsonse = userService.findUserWithdefaultPaymentMethod(user);

                return new ResponseEntity<>(repsonse, HttpStatus.OK);
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(StatusMessages.GET_USERINFO_FAILED));
            }
        } else {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(StatusMessages.USER_NOT_FOUND);
        }

    }

    @Operation(summary = "既定の決済手段を変える",
            description = "応答の本文は変更後の値。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(mediaType = "text/plain", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "入力の誤り")
    @PutMapping("/changepm")
    ResponseEntity<?> changePayment(@RequestParam("paymentMethod") String paymentMethod,
    @AuthenticationPrincipal UserDetails userDetails) {

        if (null != userDetails) {
            String username = userDetails.getUsername();

            try {
                return new ResponseEntity<>(userService.updatePaymentMethod(username, paymentMethod), HttpStatus.OK);
            } catch (RuntimeException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(new MessageResponse(ClientMessage.of(e)));
            }
        } else {
            return new ResponseEntity<>(StatusMessages.USER_NOT_FOUND, HttpStatus.UNAUTHORIZED);
        }
    }

    
    

    /**
     * 로그인 상태에서 비밀번호를 바꾼다.
     *
     * <p>현재 비밀번호가 틀리면 서비스가 예외를 던지고 그것이 400 이 된다.
     *
     * <p>응답은 JSON({@code message}) — 화면이 {@code data.message} 를 읽는다(맨 문자열이면 문구가 빈칸으로 뜬다).
     *
     * <p>[JA] ログイン状態でパスワードを変える。現在のパスワードが違えばサービスが例外を投げ、それが 400 になる。
     * 応答は JSON({@code message}) — 画面が {@code data.message} を読む(素の文字列だと文言が空欄で出る)。
     */
    @Operation(summary = "パスワードを変える",
            description = "成功するとほかの機器のログインをすべて切り、この機器には新しい REFRESH Cookie を渡す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = MessageResponse.class)))
    @ApiResponse(responseCode = "400", description = "いまのパスワードの誤り、または使えない新しいパスワード")
    @ApiResponse(responseCode = "429", description = "いまのパスワードの誤りが多すぎる")
    @PutMapping("/update-password")
    public ResponseEntity<?> updatePassword(@RequestBody PasswordRequest request,
            @AuthenticationPrincipal UserDetails userDetails,
            @org.springframework.web.bind.annotation.CookieValue(name = "REFRESH", required = false) String refresh,
            jakarta.servlet.http.HttpServletResponse response) {

        if (null == userDetails) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse(StatusMessages.USER_NOT_FOUND));
        }

        try {
            UserDetailsImpl user = (UserDetailsImpl) userDetails;
            // 강한 로그인이면 그 근거(처음 시각 · 2단계 인증)를 새 묶음에 이어 준다 — 끊기 전에 읽는다. 시각을 '지금' 으로 바꾸지 않는다:
            //    비밀번호만으로 관리자 작업의 10분 창이 다시 열린다(docs/141).
            // [JA] 強いログインなら根拠(最初の時刻 · 2 段階認証)を引き継ぐ — 切る前に読む。時刻を「今」にしない(パスワードだけで 10 分の窓が開く)。
            var proof = refreshTokenService.loginProofOf(refresh, user.getEmail())
                    .filter(com.project.userservice.security.jwt.JwtUtils.LoginProof::strong)
                    .orElseGet(() -> com.project.userservice.security.jwt.JwtUtils.LoginProof.now(false));
            userService.updatePassword(user.getId(), request.getCurrent_password(),
                    request.getNew_password());
            // 모든 로그인을 끊고(다른 기기 · 채팅 · 알림 즉시) 이 기기에는 새 로그인 묶음을 쿠키로 준다(docs/68 §14) — "비밀번호 변경
            //    전에 발급된 리프레시 토큰은 거절" 이 이 기기의 토큰에도 걸리므로, 새 토큰을 주지 않으면 이 기기도 몇 분 뒤 튕긴다.
            // [JA] 全ログインを切り、この端末には新しいファミリーを渡す — 渡さないとこの端末も数分後に弾かれる。
            refreshTokenService.revokeAll(user.getId());
            var fresh = refreshTokenService.createRefreshToken(user.getId(), proof);
            response.addCookie(jwtUtils.createCookie(com.project.userservice.constants.TokenType.REFRESH.getType(),
                    fresh.getToken(), jwtUtils.refreshTokenLifetime()));
            return ResponseEntity.ok(new MessageResponse(
                    "비밀번호가 변경되었습니다. 다른 기기에서는 다시 로그인해야 합니다."));
        } catch (com.project.userservice.security.CurrentPasswordGuard.TooManyAttemptsException e) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }


}
