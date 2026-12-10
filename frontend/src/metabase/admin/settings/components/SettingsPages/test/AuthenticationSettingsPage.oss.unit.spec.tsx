import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { apiKeyApi } from "metabase/admin/settings/api/api-key";
import { settingsApi } from "metabase/settings";
import type { ApiKey } from "metabase-types/api";

import {
  type AuthCardCase,
  pauseResumeAndDeactivate,
  setup,
  setupStatefulAuthCards,
  testApiKeys,
} from "./AuthenticationSettingsPage.setup";

const [developmentKey, productionKey] = testApiKeys;

function createApiKeys(count: number): ApiKey[] {
  return Array.from({ length: count }, (_, index) => ({
    ...productionKey,
    id: index + 1,
    name: `API key ${index + 1}`,
  }));
}

const GOOGLE_CARD: AuthCardCase = {
  name: "Google",
  cardTestId: "google-setting",
  enabledKey: "google-auth-enabled",
  configuredKey: "google-auth-configured",
  requiredKey: "google-auth-client-id",
};

const LDAP_CARD: AuthCardCase = {
  name: "LDAP",
  cardTestId: "ldap-setting",
  enabledKey: "ldap-enabled",
  configuredKey: "ldap-configured?",
  requiredKey: "ldap-host",
};

describe("AuthenticationSettingsPage (OSS)", () => {
  it("should render oss auth providers", async () => {
    await setup();

    expect(await screen.findByText("Sign in with Google")).toBeInTheDocument();
    expect(await screen.findByText("LDAP")).toBeInTheDocument();
    expect(await screen.findByText("API Keys")).toBeInTheDocument();
  });

  it("should not render EE auth providers", async () => {
    await setup();
    expect(await screen.findByText("Sign in with Google")).toBeInTheDocument();

    expect(screen.queryByText(/saml/i)).not.toBeInTheDocument();
    expect(screen.queryByText(/jwt/i)).not.toBeInTheDocument();
    expect(screen.queryByText(/scim/i)).not.toBeInTheDocument();
    expect(screen.queryByText(/User Provisioning/i)).not.toBeInTheDocument();
  });

  it("should render active badges for enabled and configured auth providers", async () => {
    await setup({
      extraSettings: {
        "google-auth-enabled": true,
        "ldap-enabled": true,
        "ldap-configured?": true,
        "google-auth-configured": true,
      },
    });

    expect(await screen.findAllByText("Active")).toHaveLength(2);
  });

  it("should show paused badges for configured but not enabled auth providers", async () => {
    await setup({
      extraSettings: {
        "google-auth-enabled": false,
        "ldap-enabled": false,
        "ldap-configured?": true,
        "google-auth-configured": true,
      },
    });

    expect(await screen.findAllByText("Paused")).toHaveLength(2);
  });

  it.each([
    { card: GOOGLE_CARD, otherCard: LDAP_CARD },
    { card: LDAP_CARD, otherCard: GOOGLE_CARD },
  ])(
    "pauses, resumes and deactivates $card.name and leaves $otherCard.name alone",
    async ({ card, otherCard }) => {
      const { settings } = await setup({
        extraSettings: {
          "google-auth-enabled": true,
          "google-auth-configured": true,
          "google-auth-client-id": "example.apps.googleusercontent.com",
          "ldap-enabled": true,
          "ldap-configured?": true,
          "ldap-host": "ldap.example.test",
        },
      });
      setupStatefulAuthCards(settings, [GOOGLE_CARD, LDAP_CARD]);

      const deactivation = await pauseResumeAndDeactivate(card, otherCard);

      expect(deactivation).toMatchObject({
        [card.enabledKey]: false,
        [card.requiredKey]: null,
      });
    },
  );

  it("should show the API keys card without a count when there are no keys", async () => {
    const { store } = await setup({ apiKeys: [] });

    const card = await screen.findByTestId("api-keys-setting");
    expect(within(card).getByText("API Keys")).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/api-key/count")).toHaveLength(
      1,
    );
    // a count of 0 changes nothing visible, so wait for it before the negative check
    await waitFor(() => {
      expect(
        apiKeyApi.endpoints.countApiKeys.select()(store.getState()).data,
      ).toBe(0);
    });
    expect(within(card).queryByTestId("card-badge")).not.toBeInTheDocument();
    expect(
      within(card).getByRole("button", { name: "Set up" }),
    ).toBeInTheDocument();
  });

  it.each([
    { apiKeys: [developmentKey], badge: "1 API Key" },
    { apiKeys: createApiKeys(3), badge: "3 API Keys" },
  ])(
    "should show the number of API keys on the API keys card ($badge)",
    async ({ apiKeys, badge }) => {
      await setup({ apiKeys });

      const card = await screen.findByTestId("api-keys-setting");
      expect(await within(card).findByTestId("card-badge")).toHaveTextContent(
        new RegExp(`^${badge}$`),
      );
      expect(
        within(card).getByRole("button", { name: "Manage" }),
      ).toBeInTheDocument();
    },
  );

  it("should fall back to the authentication tab on the user provisioning tab", async () => {
    const { store } = await setup({ tab: "user-provisioning" });

    expect(await screen.findByTestId("google-setting")).toBeInTheDocument();
    // the page picks its providers from the settings, so wait for them before the negative checks
    await waitFor(() => {
      expect(
        settingsApi.endpoints.getSessionProperties.select()(store.getState())
          .isSuccess,
      ).toBe(true);
    });
    expect(screen.getByTestId("ldap-setting")).toBeInTheDocument();
    expect(screen.getByTestId("api-keys-setting")).toBeInTheDocument();
    expect(screen.queryByTestId("saml-setting")).not.toBeInTheDocument();
    expect(screen.queryByText("User provisioning")).not.toBeInTheDocument();
  });
});
