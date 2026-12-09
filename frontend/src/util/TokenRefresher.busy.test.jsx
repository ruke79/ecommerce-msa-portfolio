import { render } from "@testing-library/react";

jest.mock("react-router-dom", () => ({ useNavigate: () => jest.fn() }));
let mockAuth;
jest.mock("store/AuthContext", () => ({
  STATUS: { IDLE: "idle", PENDING: "pending", SUCCEEDED: "succeeded", FAILED: "failed" },
  useAuthContext: () => mockAuth,
}));
jest.mock("react-hot-toast", () => ({ __esModule: true, default: Object.assign(jest.fn(), { error: jest.fn() }) }));
jest.mock("jwt-decode", () => ({ jwtDecode: () => ({ exp: 9_999_999_999, iat: 99 }) }));
let mockOnError;
const mockApi = jest.fn();
mockApi.interceptors = {
  request: { use: () => 0, eject: jest.fn() },
  response: { use: (_ok, err) => { mockOnError = err; return 0; }, eject: jest.fn() },
};
jest.mock("util/api", () => ({ __esModule: true, default: mockApi, getRequest: jest.fn(), postRequest: jest.fn() }));
jest.mock("util/authSync", () => ({ SIGNED_IN: "signed-in", SIGNED_OUT: "signed-out", subscribeAuth: () => () => {} }));

const toast = require("react-hot-toast").default;
const TokenRefresher = require("util/TokenRefresher").default;

/** 🔴 부른 쪽이 한 번 더 보낼 503(quietBusy — 상품 목록 검색)은 알리지 않는다 — 2026-12-04 메뉴를 연달아 고를 때의 알림. */
// [JA] 🔴 呼び出し側がもう一度送る 503(quietBusy — 商品一覧検索)は通知しない — 2026-12-04 メニューを続けて選んだときの通知。
describe("TokenRefresher — 503 알림", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    mockAuth = {
      login: jest.fn(), logout: jest.fn(), token: "a.b.c", user: {}, status: "succeeded",
      isAuthenticated: true, expiresAt: 9_999_999_999_000, setAuthenticationStatus: jest.fn(),
    };
    render(<TokenRefresher />);
  });

  const busy = (config) => ({ config: { url: "/catalog-service/api/search", headers: {}, ...config }, response: { status: 503, data: "" } });

  it("🔴 quietBusy 가 붙은 503 은 알리지 않고 그대로 돌려준다", async () => {
    await expect(mockOnError(busy({ quietBusy: true }))).rejects.toBeTruthy();
    expect(toast.error).not.toHaveBeenCalled();
  });

  it("그 밖의 503(다시 보낸 검색 · 다른 요청)은 예전처럼 알린다", async () => {
    await expect(mockOnError(busy({}))).rejects.toBeTruthy();
    expect(toast.error).toHaveBeenCalledTimes(1);
  });
});
