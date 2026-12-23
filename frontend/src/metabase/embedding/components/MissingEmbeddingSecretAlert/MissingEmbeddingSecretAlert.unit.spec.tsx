import fetchMock from "fetch-mock";

import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { RouterProviderMemory } from "metabase/router";
import {
  createMockSettingDefinition,
  createMockSettings,
} from "metabase-types/api/mocks";

import { MissingEmbeddingSecretAlert } from "./MissingEmbeddingSecretAlert";

function setup({
  value,
  isEnvSetting = false,
  basename,
}: {
  value?: string;
  isEnvSetting?: boolean;
  basename?: string;
}) {
  setupPropertiesEndpoints(createMockSettings());
  setupSettingsEndpoints([
    createMockSettingDefinition({
      key: "embedding-secret-key",
      value,
      is_env_setting: isEnvSetting,
      env_name: "MB_EMBEDDING_SECRET_KEY",
    }),
  ]);
  renderWithProviders(
    <RouterProviderMemory
      initialRoute={basename ?? "/"}
      basename={basename}
      routes={[{ path: "*", element: <MissingEmbeddingSecretAlert /> }]}
    />,
  );
}

// The settings request starts after the first render, so we wait for it before we settle.
async function waitForSettings() {
  await waitFor(() =>
    expect(fetchMock.callHistory.called("settings-list")).toBe(true),
  );
  await waitForRequestsToSettle();
}

describe("MissingEmbeddingSecretAlert", () => {
  it("links to the secret key field of the Security page in a new tab", async () => {
    setup({});

    expect(
      await screen.findByText(/There is no embedding secret key yet/),
    ).toBeInTheDocument();
    const link = screen.getByRole("link", {
      name: "Embedding security settings",
    });
    expect(link).toHaveAttribute("href", "/embedding/security");
    expect(link).toHaveAttribute("target", "_blank");
  });

  it("keeps the subpath of the instance in the link", async () => {
    setup({ basename: "/metabase" });

    expect(
      await screen.findByRole("link", { name: "Embedding security settings" }),
    ).toHaveAttribute("href", "/metabase/embedding/security");
  });

  it("shows nothing when an environment variable sets the secret key", async () => {
    setup({ isEnvSetting: true });

    await waitForSettings();

    expect(
      screen.queryByText(/There is no embedding secret key yet/),
    ).not.toBeInTheDocument();
  });

  it("shows nothing when a secret key exists", async () => {
    setup({ value: "**********ff" });

    await waitForSettings();

    expect(
      screen.queryByText(/There is no embedding secret key yet/),
    ).not.toBeInTheDocument();
  });
});
