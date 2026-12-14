import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupPropertiesEndpoints,
  setupSettingEndpoint,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { Settings, VersionInfo } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockVersion,
  createMockVersionInfo,
  createMockVersionInfoRecord as mockVersion,
} from "metabase-types/api/mocks";

import { WhatsNewNotification } from "./WhatsNewNotification";

const LAST_ACK_SETTINGS_URL = `path:/api/setting/last-acknowledged-version`;

const getNotificationLink = () =>
  screen.findByRole("link", { name: /see what's new/i });
const queryNotificationLink = () =>
  screen.queryByRole("link", { name: /see what's new/i });

type SetupOpts = {
  settings?: Settings;
  versionInfo?: VersionInfo;
  isEmbedded?: boolean;
};

function setup({
  settings = createMockSettings({
    version: createMockVersion({ tag: "v0.48.0" }),
    "last-acknowledged-version": null,
  }),
  versionInfo = createMockVersionInfo({
    latest: mockVersion({ version: "v0.48.2" }),
    older: [
      mockVersion({ version: "v0.48.1" }),
      mockVersion({
        version: "v0.48.0",
        announcement_url: "https://metabase.com/releases/48",
      }),
      mockVersion({ version: "v0.47.0" }),
    ],
  }),
  isEmbedded = false,
}: SetupOpts = {}) {
  window.overrideIsWithinIframe = isEmbedded;
  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints([]);
  setupSettingEndpoint({
    settingKey: "version-info",
    settingValue: versionInfo,
  });
  const settingsState = mockSettings(settings);
  setupEnterprisePlugins();
  return renderWithProviders(<WhatsNewNotification />, {
    storeInitialState: createMockState({ settings: settingsState }),
    withUndos: true,
  });
}

describe("WhatsNewNotification", () => {
  afterEach(() => {
    window.overrideIsWithinIframe = false;
  });
  describe("display logic", () => {
    it("shows the notification if the last acknowledged version is null", async () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.0" }),
          "last-acknowledged-version": null,
        }),
      });
      expect(await getNotificationLink()).toBeInTheDocument();
    });

    it("hides the notification if whitelabeling is being used", async () => {
      setup({
        settings: createMockSettings({
          "last-acknowledged-version": null,
          version: createMockVersion({ tag: "v0.48.0" }),
          "token-features": createMockTokenFeatures({ whitelabel: true }),
          "application-name": "My App",
        }),
      });
      await waitFor(() => {
        expect(queryNotificationLink()).not.toBeInTheDocument();
      });
    });

    it("hides the notification if embedding", async () => {
      setup({
        isEmbedded: true,
        settings: createMockSettings({
          "last-acknowledged-version": null,
          version: createMockVersion({ tag: "v0.48.0" }),
        }),
      });
      await waitFor(() => {
        expect(queryNotificationLink()).not.toBeInTheDocument();
      });
    });

    it("shows the notification for a version in the range (last acknowledged, currentVersion]", async () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.2" }),
          "last-acknowledged-version": "v0.47.1",
        }),
      });
      expect(await getNotificationLink()).toBeInTheDocument();
    });

    it("shows the notification if the last acknowledged version is the previous major", async () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.0" }),
          "last-acknowledged-version": "v0.47.0",
        }),
      });
      expect(await getNotificationLink()).toBeInTheDocument();
    });

    it("hides the notification if the latest version is not newer than acknowledged", async () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.2" }),
          "last-acknowledged-version": "v0.48.2",
        }),
      });
      await waitFor(() => {
        expect(queryNotificationLink()).not.toBeInTheDocument();
      });
    });

    it("hides the notification if the latest version is not newer than current (and nothing acknowledged)", async () => {
      setup({
        versionInfo: createMockVersionInfo({
          latest: mockVersion({ version: "v0.48.2" }),
          older: [],
        }),
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.2" }),
          "last-acknowledged-version": null,
        }),
      });
      await waitFor(() => {
        expect(queryNotificationLink()).not.toBeInTheDocument();
      });
    });
  });

  describe("link behaviour", () => {
    it("opens release notes in a new tab", async () => {
      setup({});
      expect(await getNotificationLink()).toHaveAttribute("target", "_blank");
    });

    it("acknowledges the current version when dismissed", async () => {
      fetchMock.putOnce(LAST_ACK_SETTINGS_URL, { status: 200, body: {} });
      const currentVersionTag = "v0.48.0";
      setup({
        settings: createMockSettings({
          "last-acknowledged-version": null,
          version: createMockVersion({ tag: currentVersionTag }),
        }),
      });
      const dismissButton = await screen.findByRole("button", {
        name: "Dismiss notification",
      });
      await userEvent.click(dismissButton);

      await waitFor(() => {
        expect(fetchMock.callHistory.called(LAST_ACK_SETTINGS_URL)).toBe(true);
      });

      await waitFor(() => {
        const calls = fetchMock.callHistory.calls(LAST_ACK_SETTINGS_URL);
        const lastCall = calls[calls.length - 1];
        expect(lastCall?.request?.method).toBe("PUT");
      });

      await waitFor(() => {
        const body = fetchMock.callHistory.lastCall(LAST_ACK_SETTINGS_URL)
          ?.options.body;
        expect(typeof body).toBe("string");
        const parsed: unknown =
          typeof body === "string" ? JSON.parse(body) : undefined;
        expect(parsed).toEqual({ value: currentVersionTag });
      });
    });

    it("shows an error when acknowledgement fails", async () => {
      setupUpdateSettingEndpoint({
        status: 500,
        body: { message: "Could not acknowledge version" },
      });
      setup();
      await userEvent.click(
        await screen.findByRole("button", { name: "Dismiss notification" }),
      );
      expect(
        await screen.findByText("Could not acknowledge version"),
      ).toBeInTheDocument();
      expect(await getNotificationLink()).toBeInTheDocument();
    });

    it("links to the most recent eligible release notes", async () => {
      const expectedUrl = "https://metabase.com/releases/48";
      setup({
        versionInfo: createMockVersionInfo({
          latest: mockVersion({
            version: "v0.48.0",
            announcement_url: expectedUrl,
          }),
          older: [
            mockVersion({
              version: "v0.47.0",
              announcement_url: "https://metabase.com/releases/47",
            }),
            mockVersion({
              version: "v0.46.0",
              announcement_url: "https://metabase.com/releases/46",
            }),
          ],
        }),
        settings: createMockSettings({
          version: createMockVersion({ tag: "v0.48.0" }),
          "last-acknowledged-version": "v0.46.0",
        }),
      });

      expect(await getNotificationLink()).toHaveAttribute("href", expectedUrl);
    });
  });
});
