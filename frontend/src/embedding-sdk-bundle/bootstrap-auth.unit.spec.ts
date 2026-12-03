import fetchMock from "fetch-mock";

import { setupSsoDiscoveryEndpointError } from "__support__/server-mocks/session";
import { waitFor } from "__support__/ui";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";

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
  });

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
