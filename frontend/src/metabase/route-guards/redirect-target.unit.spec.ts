import {
  clearStoredRedirectUrl,
  getLoginUrl,
  getRedirectUrl,
  getSsoRedirectUrl,
  isBackendOnlyPath,
} from "./redirect-target";

describe("isBackendOnlyPath", () => {
  it("should return true for /oauth/ paths", () => {
    expect(isBackendOnlyPath("/oauth/authorize")).toBe(true);
    expect(isBackendOnlyPath("/oauth/authorize/decision")).toBe(true);
    expect(isBackendOnlyPath("/oauth/token")).toBe(true);
  });

  it("should return true for /auth/sso/ paths", () => {
    expect(isBackendOnlyPath("/auth/sso/slack-connect")).toBe(true);
    expect(isBackendOnlyPath("/auth/sso/slack-connect/callback")).toBe(true);
    expect(isBackendOnlyPath("/auth/sso/my-provider")).toBe(true);
  });

  it("should return false for frontend paths", () => {
    expect(isBackendOnlyPath("/")).toBe(false);
    expect(isBackendOnlyPath("/auth/login")).toBe(false);
    expect(isBackendOnlyPath("/collection/root")).toBe(false);
    expect(isBackendOnlyPath("/question/1")).toBe(false);
  });

  it("should not match partial prefixes", () => {
    expect(isBackendOnlyPath("/oauthx/foo")).toBe(false);
  });
});

describe("login redirect target (metabase#85431)", () => {
  const LONG_TARGET = `/question#${"a".repeat(3000)}`;

  afterEach(() => {
    jest.restoreAllMocks();
    window.sessionStorage.clear();
    window.history.replaceState({}, "", "/");
  });

  it("keeps a short target in the login URL", () => {
    expect(getLoginUrl("/dashboard/1#comment-5")).toBe(
      "/auth/login?redirect=%2Fdashboard%2F1%23comment-5",
    );
    expect(getSsoRedirectUrl(undefined)).toBeUndefined();
  });

  it("keeps a long target in session storage instead of the login URL", () => {
    expect(getLoginUrl(LONG_TARGET)).toBe("/auth/login");
    expect(getRedirectUrl()).toBe(LONG_TARGET);
  });

  it("keeps a long target in the login URL when session storage is unavailable", () => {
    jest.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("storage is disabled");
    });

    const loginUrl = getLoginUrl(LONG_TARGET);

    expect(new URL(loginUrl, window.location.origin).pathname).toBe(
      "/auth/login",
    );
    expect(
      new URL(loginUrl, window.location.origin).searchParams.get("redirect"),
    ).toBe(LONG_TARGET);
  });

  it("sends SSO back to the login page while a target is stored", () => {
    getLoginUrl(LONG_TARGET);

    expect(getSsoRedirectUrl(undefined)).toBe("/auth/login");
    expect(getSsoRedirectUrl("/dashboard/1")).toBe("/dashboard/1");
  });

  it("prefers the redirect param over a stored target", () => {
    getLoginUrl(LONG_TARGET);
    window.history.replaceState(
      {},
      "",
      "/auth/login?redirect=%2Fdashboard%2F1",
    );

    expect(getRedirectUrl()).toBe("/dashboard/1");
  });

  it("does not use a stored target on another origin", () => {
    getLoginUrl(`https://other.example/${"a".repeat(3000)}`);

    expect(getRedirectUrl()).toBe("/");
  });

  it("forgets the stored target once cleared", () => {
    getLoginUrl(LONG_TARGET);
    clearStoredRedirectUrl();

    expect(getRedirectUrl()).toBe("/");
    expect(getSsoRedirectUrl(undefined)).toBeUndefined();
  });
});
