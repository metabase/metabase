import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupSlackManifestEndpoint,
} from "__support__/server-mocks";
import { setupWebhookChannelsEndpoint } from "__support__/server-mocks/channel";
import { renderWithProviders, screen } from "__support__/ui";
import type { SettingKey } from "metabase-types/api";
import {
  createMockSettingDefinition,
  createMockSettings,
} from "metabase-types/api/mocks";
import { createMockSettingsState } from "metabase-types/store/mocks";

import { NotificationSettingsPage } from "./NotificationSettingsPage";

const setup = async ({
  isSlackTokenValid = true,
  isSlackAppConfigured = true,
  isSlackBotConfigured = false,
}: {
  isSlackTokenValid?: boolean;
  isSlackAppConfigured?: boolean;
  isSlackBotConfigured?: boolean;
} = {}) => {
  const settings = createMockSettings({
    "slack-token-valid?": isSlackTokenValid,
    "slack-app-configured?": isSlackAppConfigured,
    "slack-bot-configured?": isSlackBotConfigured,
  });

  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints(
    Object.entries(settings).map(([key, value]) =>
      createMockSettingDefinition({ key: key as SettingKey, value }),
    ),
  );
  setupSlackManifestEndpoint();
  setupWebhookChannelsEndpoint();

  renderWithProviders(<NotificationSettingsPage />, {
    storeInitialState: {
      settings: createMockSettingsState(settings),
    },
  });

  await screen.findByText("Notifications");
};

describe("NotificationSettingsPage", () => {
  it("shows Slack status inside the card when connected", async () => {
    await setup();

    expect(screen.getByText("Slack app is working")).toBeInTheDocument();
  });

  it("shows Slack error status when the token is invalid", async () => {
    await setup({ isSlackTokenValid: false });

    expect(screen.getByText("Slack app is not working.")).toBeInTheDocument();
  });

  it("shows the upgrade notice when only the deprecated bot token is set", async () => {
    await setup({ isSlackAppConfigured: false, isSlackBotConfigured: true });

    expect(screen.getByText(/upgrade to Slack Apps/)).toBeInTheDocument();
    expect(screen.queryByText("Connect to Slack")).not.toBeInTheDocument();
  });

  it("shows connect CTA when the Slack app is not configured", async () => {
    await setup({ isSlackAppConfigured: false });

    expect(screen.getByText("Connect to Slack")).toBeInTheDocument();
  });
});
