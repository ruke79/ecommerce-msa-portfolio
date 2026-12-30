import { useLocation } from "react-router-dom";

import { useLogout } from "hook/hooks";
import { useTranslation } from "i18n/I18nProvider";

/** 서버(common AdminReauthRequiredException.CODE)가 붙이는 표식. [JA] サーバーが付ける印。 */
export const isAdminReauth = (error) =>
    Boolean(error?.response?.data?.errors?.includes?.("admin_reauth_required"));

/**
 * 관리자 계정은 로그인한 지 10분이 지나면 환불할 수 없다(docs/141) — 까닭과 다시 로그인하는 버튼. 로그인하면 이 화면으로 돌아온다.
 * [JA] 管理者アカウントはログインから 10 分を過ぎると返金できない — 理由と再ログインのボタン。ログイン後はこの画面に戻る。
 */
export default function AdminReauthNotice() {
    const { t } = useTranslation();
    const { pathname, search } = useLocation();
    const { logout, isPending } = useLogout(false, `${pathname}${search}`);

    return (
        <div role="alert" className="mt-2 rounded border border-amber-400 bg-amber-50 p-3 text-sm text-slate-800">
            <p>{t("refund.reauth.reason")}</p>
            <button
                type="button"
                disabled={isPending}
                onClick={() => logout()}
                className="mt-2 w-full rounded bg-amazon-blue_light py-2 text-white disabled:opacity-50"
            >
                {t("refund.reauth.action")}
            </button>
        </div>
    );
}
