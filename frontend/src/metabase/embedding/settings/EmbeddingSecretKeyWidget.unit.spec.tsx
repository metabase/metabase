import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGenerateRandomTokenEndpoint,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import {
  createMockSettingDefinition,
  createMockSettings,
} from "metabase-types/api/mocks";

import { EmbeddingSecretKeyWidget } from "./EmbeddingSecretKeyWidget";

const GENERATED_KEY = "a".repeat(64);
const MASKED_KEY = "**********ff";

interface SetupOpts {
  isEnvSetting?: boolean;
  value?: string;
}

function setup({ isEnvSetting = false, value = MASKED_KEY }: SetupOpts = {}) {
  setupPropertiesEndpoints(createMockSettings());
  setupSettingsEndpoints([
    createMockSettingDefinition({
      key: "embedding-secret-key",
      value,
      is_env_setting: isEnvSetting,
      env_name: "MB_EMBEDDING_SECRET_KEY",
    }),
  ]);
  setupUpdateSettingEndpoint();
  setupGenerateRandomTokenEndpoint(GENERATED_KEY);
  renderWithProviders(<EmbeddingSecretKeyWidget />, { withUndos: true });
}

const settingUpdates = () => fetchMock.callHistory.calls("update-setting");

async function regenerateKey() {
  await userEvent.click(
    await screen.findByRole("button", { name: "Regenerate key" }),
  );
  await userEvent.click(screen.getByRole("button", { name: "Yes" }));
  await waitFor(() =>
    expect(screen.getByLabelText("New secret key")).toHaveValue(GENERATED_KEY),
  );
}

describe("EmbeddingSecretKeyWidget", () => {
  it("shows the API mask read-only without a copy button", async () => {
    setup();
    await waitFor(() =>
      expect(screen.getByRole("textbox")).toHaveValue(MASKED_KEY),
    );
    expect(screen.getByRole("textbox")).toHaveAttribute("readonly");
    expect(
      screen.queryByRole("button", { name: "Copy" }),
    ).not.toBeInTheDocument();
  });

  it("asks for confirmation and saves nothing on cancel", async () => {
    setup();
    await userEvent.click(
      await screen.findByRole("button", { name: "Regenerate key" }),
    );
    expect(
      screen.getByRole("dialog", { name: "Regenerate embedding key?" }),
    ).toHaveTextContent(
      "This will cause existing embeds to stop working until they are updated with the new key.",
    );
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(settingUpdates()).toHaveLength(0);
    expect(fetchMock.callHistory.calls("generate-random-token")).toHaveLength(
      0,
    );
    expect(screen.getByRole("textbox")).toHaveValue(MASKED_KEY);
  });

  it("shows the new key once and saves it only on Done without returning it in settings", async () => {
    setup();
    await regenerateKey();
    const modal = screen.getByRole("dialog", { name: "Store your new key" });
    expect(
      within(modal).getByRole("button", { name: "Copy" }),
    ).toBeInTheDocument();
    expect(
      within(modal).queryByRole("button", { name: "Cancel" }),
    ).not.toBeInTheDocument();
    expect(settingUpdates()).toHaveLength(0);
    await userEvent.click(within(modal).getByRole("button", { name: "Done" }));
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(settingUpdates()).toHaveLength(1);
    expect(settingUpdates()[0]?.options.body).toBe(
      JSON.stringify({ value: GENERATED_KEY }),
    );
    expect(screen.getByRole("textbox")).toHaveValue(MASKED_KEY);
    expect(screen.queryByDisplayValue(GENERATED_KEY)).not.toBeInTheDocument();
  });

  it("opens generation directly with no key and cancels without saving", async () => {
    setup({ value: "" });
    await userEvent.click(
      await screen.findByRole("button", { name: "Generate key" }),
    );
    const modal = screen.getByRole("dialog", { name: "Create a secret key" });
    await waitFor(() =>
      expect(within(modal).getByLabelText("New secret key")).toHaveValue(
        GENERATED_KEY,
      ),
    );
    await userEvent.click(
      within(modal).getByRole("button", { name: "Cancel" }),
    );
    expect(settingUpdates()).toHaveLength(0);
    expect(screen.getByRole("textbox")).toHaveValue("");
  });

  it("saves the first key on Create", async () => {
    setup({ value: "" });
    await userEvent.click(
      await screen.findByRole("button", { name: "Generate key" }),
    );
    await waitFor(() =>
      expect(screen.getByRole("button", { name: "Create" })).toBeEnabled(),
    );
    await userEvent.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(settingUpdates()).toHaveLength(1);
    expect(settingUpdates()[0]?.options.body).toBe(
      JSON.stringify({ value: GENERATED_KEY }),
    );
  });

  it("shows one error and keeps the generated key when saving fails", async () => {
    setup();
    setupUpdateSettingEndpoint({
      status: 500,
      body: { message: "Could not save key" },
    });
    await regenerateKey();
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(await screen.findAllByText("Could not save key")).toHaveLength(1);
    expect(screen.getByLabelText("New secret key")).toHaveValue(GENERATED_KEY);
    expect(settingUpdates()).toHaveLength(1);
  });

  it("shows no button for an environment secret", async () => {
    setup({ isEnvSetting: true });
    expect(
      await screen.findByText(/MB_EMBEDDING_SECRET_KEY/),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("embedding-secret-key-setting")).queryByRole(
        "button",
      ),
    ).not.toBeInTheDocument();
  });
});
