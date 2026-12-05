import { createMockSettingsState, createMockState } from "__support__/state";
import { renderWithProviders, waitFor } from "__support__/ui";
import { getLoginUrl } from "metabase/route-guards/redirect-target";
import * as domUtils from "metabase/utils/dom";
import * as iframeUtils from "metabase/utils/iframe";

import { SsoButton } from "./SsoButton";

const SITE_URL = "http://metabase.test";

const setup = () => {
  const state = createMockState({
    settings: createMockSettingsState({
      "site-url": SITE_URL,
    }),
  });

  // simulate ebmedding
  jest.spyOn(iframeUtils, "isWithinIframe").mockReturnValue(true);

  renderWithProviders(<SsoButton />, { storeInitialState: state });
};

describe("SSOButton", () => {
  afterEach(() => {
    jest.restoreAllMocks();
    window.sessionStorage.clear();
  });

  it("should login immediately when embedded", async () => {
    jest.spyOn(domUtils, "redirect").mockImplementation(() => undefined);

    setup();

    await waitFor(() => {
      expect(domUtils.redirect).toHaveBeenCalledTimes(1);
    });

    // can't change window.location in jsdom, so have to check a wrapper
    expect(domUtils.redirect).toHaveBeenCalledWith(`${SITE_URL}/auth/sso`);
  });

  it("returns to the login page after SSO when a long target is stored (metabase#85431)", async () => {
    jest.spyOn(domUtils, "redirect").mockImplementation(() => undefined);
    getLoginUrl(`/question#${"a".repeat(3000)}`);

    setup();

    await waitFor(() => {
      expect(domUtils.redirect).toHaveBeenCalledTimes(1);
    });
    expect(domUtils.redirect).toHaveBeenCalledWith(
      `${SITE_URL}/auth/sso?redirect=%2Fauth%2Flogin`,
    );
  });
});
