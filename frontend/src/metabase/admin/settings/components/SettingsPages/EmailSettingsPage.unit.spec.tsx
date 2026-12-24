import userEvent from "@testing-library/user-event";

import {
  countRequests,
  findRequests,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { createMockSettingsState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { UndoListing } from "metabase/common/components/UndoListing";
import type { SettingKey } from "metabase-types/api";
import {
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { EmailSettingsPage } from "./EmailSettingsPage";

const setup = async (props: {
  disablePremiumFeatures?: boolean;
  hosted?: boolean;
}) => {
  const emailSettings = {
    "email-from-name": "Metatest",
    "email-from-address": "replies@metatest.com",
    "token-features": createMockTokenFeatures({
      email_allow_list: !props.disablePremiumFeatures,
      email_restrict_recipients: !props.disablePremiumFeatures,
      hosting: !!props.hosted,
    }),
    "is-hosted?": !!props.hosted,
    "email-configured?": true,
  } as const;

  const settings = createMockSettings(emailSettings);

  setupPropertiesEndpoints(settings);
  setupUpdateSettingEndpoint();
  setupSettingsEndpoints(
    Object.entries(settings).map(([key, value]) =>
      // Unjustified type cast. FIXME
      createMockSettingDefinition({ key: key as SettingKey, value }),
    ),
  );

  renderWithProviders(
    <div>
      <EmailSettingsPage />
      <UndoListing />
    </div>,
    {
      storeInitialState: {
        settings: createMockSettingsState(settings),
      },
    },
  );

  await screen.findByText(props.hosted ? /SMTP/ : "From Name");
  await waitFor(async () => {
    const gets = await findRequests("GET");
    expect(gets).toHaveLength(2); // 2 settings fetches
  });
};

// The inputs are disabled while a setting saves.
const findEnabledInput = (value: string) =>
  waitFor(() => {
    const input = screen.getByDisplayValue(value);
    expect(input).toBeEnabled();
    return input;
  });

describe("EmailSettingsPage", () => {
  it("should render an EmailSettingsPage", async () => {
    await setup({});
    [
      "From Name",
      "From Address",
      "Reply-To Address",
      "Add Recipients as CC or BCC",
      "Approved domains for notifications",
      "Suggest recipients on dashboard subscriptions and alerts",
    ].forEach((text) => {
      expect(screen.getByText(text)).toBeInTheDocument();
    });
  });

  it("should not render premium features missing from token", async () => {
    await setup({ disablePremiumFeatures: true });
    [
      "Approved domains for notifications",
      "Suggest recipients on dashboard subscriptions and alerts",
    ].forEach((text) => {
      expect(screen.queryByText(text)).not.toBeInTheDocument();
    });
  });

  it("should update multiple settings", async () => {
    await setup({});

    const blur = async () => {
      const elementOutside = screen.getByText("Add Recipients as CC or BCC");
      await userEvent.click(elementOutside); // blur
    };

    const nameInput = await findEnabledInput("Metatest");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Meta Best");
    const settingsRequestCountBeforeSave = countRequests("GET", "/api/setting");
    await blur();
    await screen.findByDisplayValue("Meta Best");
    // The save disables every input while its refetch runs, so an input that
    // is enabled before the refetch ends can still be disabled while the test
    // types. Once the refetch has its response, an input only becomes enabled.
    await waitFor(() =>
      expect(countRequests("GET", "/api/setting")).toBeGreaterThan(
        settingsRequestCountBeforeSave,
      ),
    );
    await waitForRequestsToSettle();

    const emailInput = await findEnabledInput("replies@metatest.com");
    await userEvent.clear(emailInput);
    await userEvent.type(emailInput, "support@metatest.com");
    await blur();
    await screen.findByDisplayValue("support@metatest.com");

    await waitFor(async () => {
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(2);
    });

    const puts = await findRequests("PUT");
    const { url: namePutUrl, body: namePutBody } = puts[0];
    const { url: emailPutUrl, body: emailPutBody } = puts[1];

    expect(namePutUrl).toContain("/api/setting/email-from-name");
    expect(namePutBody).toEqual({ value: "Meta Best" });

    expect(emailPutUrl).toContain("/api/setting/email-from-address");
    expect(emailPutBody).toEqual({ value: "support@metatest.com" });

    await waitFor(() => {
      const toasts = screen.getAllByLabelText("check_filled icon");
      expect(toasts).toHaveLength(2);
    });
  });
});
