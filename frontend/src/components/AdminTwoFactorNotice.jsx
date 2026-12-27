import { Link } from "react-router-dom";
import { useTranslation } from "i18n/I18nProvider";

/**
 * 2단계 인증 없이 로그인한 관리자에게 관리자 화면 대신 보인다(docs/141). 서버가 이미 관리자 역할을 주지 않았다.
 *
 * <p>[JA] 2 段階認証なしでログインした管理者に、管理画面の代わりに見せる。サーバーは既に管理者の役割を与えていない。
 */
const AdminTwoFactorNotice = () => {
  const { t } = useTranslation();
  return (
    <main className="mx-auto max-w-xl px-4 py-16" role="alert">
      <h1 className="text-xl font-semibold">{t("admin.two_factor.title")}</h1>
      <p className="mt-4">{t("admin.two_factor.enrolled")}</p>
      <p className="mt-2">{t("admin.two_factor.not_enrolled")}</p>
      <Link className="mt-6 inline-block underline" to="/profile/security">
        {t("admin.two_factor.open_security")}
      </Link>
    </main>
  );
};

export default AdminTwoFactorNotice;
