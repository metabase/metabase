import fetchMock from "fetch-mock";

import { setupSsoDiscoveryEndpointError } from "__support__/server-mocks/session";
import { act, waitFor } from "__support__/ui";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import { defer } from "metabase/utils/promise";

import { waitForAuthConfigAndStartEarlyAuthFlow } from "./bootstrap-auth";

const INSTANCE_URL = "http://localhost:3000";

describe("waitForAuthConfigAndStartEarlyAuthFlow", () => {
  beforeEach(() => {
    delete window.METABASE_EMBEDDING_SDK_AUTH_STATE;
    setupSsoDiscoveryEndpointError();
  });

  afterEach(() => {
    ensureMetabaseProviderPropsStore().cleanup();
    delete window.METABASE_EMBEDDING_SDK_AUTH_STATE;
    jest.restoreAllMocks();
  });

  it("saves the start and end of each auth request in the auth state", async () => {
    const AUTH_START_MS = 100;
    const SSO_DISCOVERY_END_MS = 120;
    const JWT_ACQUISITION_END_MS = 200;
    const JWT_EXCHANGE_END_MS = 250;
    const USER_AND_SETTINGS_END_MS = 300;

    // We move the clock by hand in this test
    let nowMs = AUTH_START_MS;
    jest.spyOn(performance, "now").mockImplementation(() => nowMs);

    fetchMock.removeRoute("auth-sso");
    fetchMock.get("path:/auth/sso", () => {
      nowMs = SSO_DISCOVERY_END_MS;
      return { method: "jwt", url: "/sso/metabase" };
    });
    fetchMock.post("path:/auth/sso", () => {
      nowMs = JWT_EXCHANGE_END_MS;
      return { id: "session-id", exp: 1 };
    });
    const userAndSettingsResponses = defer<void>();
    fetchMock.get("path:/api/user/current", async () => {
      await userAndSettingsResponses.promise;
      return { id: 1 };
    });
    fetchMock.get("path:/api/session/properties", async () => {
      await userAndSettingsResponses.promise;
      return {};
    });

    ensureMetabaseProviderPropsStore().setProps({
      authConfig: {
        metabaseInstanceUrl: INSTANCE_URL,
        fetchRequestToken: async () => {
          nowMs = JWT_ACQUISITION_END_MS;
          return { jwt: "signed-jwt" };
        },
      },
    });

    waitForAuthConfigAndStartEarlyAuthFlow();

    // The two requests run in parallel, so we move the clock only after both have started
    await waitFor(() => {
      expect(fetchMock.callHistory.called("path:/api/user/current")).toBe(true);
      expect(fetchMock.callHistory.called("path:/api/session/properties")).toBe(
        true,
      );
    });
    nowMs = USER_AND_SETTINGS_END_MS;
    userAndSettingsResponses.resolve();

    await waitFor(() => {
      expect(window.METABASE_EMBEDDING_SDK_AUTH_STATE?.status).toBe(
        "completed",
      );
    });
    expect(window.METABASE_EMBEDDING_SDK_AUTH_STATE?.initMarks).toEqual({
      sso_discovery_start: AUTH_START_MS,
      sso_discovery_end: SSO_DISCOVERY_END_MS,
      jwt_acquisition_start: SSO_DISCOVERY_END_MS,
      jwt_acquisition_end: JWT_ACQUISITION_END_MS,
      jwt_exchange_start: JWT_ACQUISITION_END_MS,
      jwt_exchange_end: JWT_EXCHANGE_END_MS,
      current_user_start: JWT_EXCHANGE_END_MS,
      current_user_end: USER_AND_SETTINGS_END_MS,
      session_properties_start: JWT_EXCHANGE_END_MS,
      session_properties_end: USER_AND_SETTINGS_END_MS,
    });
  });

  it.each([
    { outcome: "succeeds", userResponse: { id: 1 } },
    { outcome: "fails", userResponse: 500 },
  ])(
    "does not write its result when it $outcome after its state was cleared",
    async ({ userResponse }) => {
      jest.spyOn(console, "error").mockImplementation(() => {});

      fetchMock.removeRoute("auth-sso");
      fetchMock.get("path:/auth/sso", { method: "jwt", url: "/sso/metabase" });
      fetchMock.post("path:/auth/sso", { id: "session-id", exp: 1 });
      const userAndSettingsResponses = defer<void>();
      fetchMock.get("path:/api/user/current", async () => {
        await userAndSettingsResponses.promise;
        return userResponse;
      });
      fetchMock.get("path:/api/session/properties", async () => {
        await userAndSettingsResponses.promise;
        return {};
      });

      ensureMetabaseProviderPropsStore().setProps({
        authConfig: {
          metabaseInstanceUrl: INSTANCE_URL,
          fetchRequestToken: async () => ({ jwt: "signed-jwt" }),
        },
      });

      waitForAuthConfigAndStartEarlyAuthFlow();
      await waitFor(() => {
        expect(
          fetchMock.callHistory.called("path:/api/session/properties"),
        ).toBe(true);
      });

      delete window.METABASE_EMBEDDING_SDK_AUTH_STATE;
      userAndSettingsResponses.resolve();
      await act(() => fetchMock.callHistory.flush(true));

      expect(window.METABASE_EMBEDDING_SDK_AUTH_STATE).toBeUndefined();
    },
  );

  it("should skip SSO discovery for guest auth config", async () => {
    ensureMetabaseProviderPropsStore().setProps({
      authConfig: { metabaseInstanceUrl: INSTANCE_URL, isGuest: true },
    });

    waitForAuthConfigAndStartEarlyAuthFlow();
    await waitFor(() => {
      expect(window.METABASE_EMBEDDING_SDK_AUTH_STATE).toEqual({
        status: "skipped",
      });
    });
    await waitFor(() => {
      expect(fetchMock.callHistory.called("auth-sso")).toBe(false);
    });
  });
});
