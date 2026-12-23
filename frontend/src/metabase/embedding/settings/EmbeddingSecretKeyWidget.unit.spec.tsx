import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGenerateRandomTokenEndpoint,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { defer } from "metabase/utils/promise";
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

const NEW_KEY_DIALOG = "Copy and save this secret key";

async function findGenerateKeyButton() {
  const button = await screen.findByRole("button", { name: "Generate key" });
  await waitFor(() => expect(button).toBeEnabled());
  return button;
}

async function confirmRegenerate() {
  await userEvent.click(
    await screen.findByRole("button", { name: "Regenerate key" }),
  );
  await userEvent.click(screen.getByRole("button", { name: "Regenerate" }));
}

async function expectNewKeyDialog() {
  const modal = await screen.findByRole("dialog", { name: NEW_KEY_DIALOG });
  expect(within(modal).getByLabelText("New secret key")).toHaveValue(
    GENERATED_KEY,
  );
  return modal;
}

async function closeWithDone(modal: HTMLElement) {
  await userEvent.click(within(modal).getByRole("button", { name: "Done" }));
  await waitFor(() =>
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
  );
}

const expectSavedOnce = () => {
  expect(settingUpdates()).toHaveLength(1);
  expect(settingUpdates()[0]?.options.body).toBe(
    JSON.stringify({ value: GENERATED_KEY }),
  );
};

describe("EmbeddingSecretKeyWidget", () => {
  it("shows the existing key masked and read-only, without a copy button", async () => {
    setup();
    await waitFor(() =>
      expect(screen.getByRole("textbox")).toHaveValue(MASKED_KEY),
    );
    expect(screen.getByRole("textbox")).toHaveAttribute("readonly");
    expect(
      screen.queryByRole("button", { name: "Copy" }),
    ).not.toBeInTheDocument();
  });

  it("does not let the admin generate a key before the setting loads", async () => {
    setup();
    const settingsResponse = defer<void>();
    fetchMock.modifyRoute("settings-list", {
      response: () =>
        settingsResponse.promise.then(() => [
          createMockSettingDefinition({
            key: "embedding-secret-key",
            value: MASKED_KEY,
          }),
        ]),
    });

    expect(screen.getByRole("button", { name: "Generate key" })).toBeDisabled();

    settingsResponse.resolve();
    expect(
      await screen.findByRole("button", { name: "Regenerate key" }),
    ).toBeInTheDocument();
  });

  it("asks for confirmation and saves nothing on cancel", async () => {
    setup();
    await userEvent.click(
      await screen.findByRole("button", { name: "Regenerate key" }),
    );
    const dialog = screen.getByRole("dialog", {
      name: "Regenerate embedding key?",
    });
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Cancel" }),
    );
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(settingUpdates()).toHaveLength(0);
    expect(fetchMock.callHistory.calls("generate-random-token")).toHaveLength(
      0,
    );
  });

  it("saves a new key on Regenerate, then shows it once until the user presses Done", async () => {
    setup();
    await confirmRegenerate();
    const modal = await expectNewKeyDialog();
    expectSavedOnce();

    await closeWithDone(modal);
    expect(screen.getByRole("textbox")).toHaveValue(MASKED_KEY);
    expect(screen.queryByDisplayValue(GENERATED_KEY)).not.toBeInTheDocument();
  });

  it("saves the first key on Generate key, then shows it until the user presses Done", async () => {
    setup({ value: "" });
    await userEvent.click(await findGenerateKeyButton());
    const modal = await expectNewKeyDialog();
    expectSavedOnce();

    await closeWithDone(modal);
    expect(screen.queryByDisplayValue(GENERATED_KEY)).not.toBeInTheDocument();
  });

  it("keeps Generate key off after the first save until the setting reloads", async () => {
    setup({ value: "" });
    const generateButton = await findGenerateKeyButton();
    const settingsReload = defer<void>();
    fetchMock.modifyRoute("settings-list", {
      response: () =>
        settingsReload.promise.then(() => [
          createMockSettingDefinition({
            key: "embedding-secret-key",
            value: MASKED_KEY,
          }),
        ]),
    });

    await userEvent.click(generateButton);
    await closeWithDone(await expectNewKeyDialog());
    expect(screen.getByRole("button", { name: "Generate key" })).toBeDisabled();

    settingsReload.resolve();
    expect(
      await screen.findByRole("button", { name: "Regenerate key" }),
    ).toBeInTheDocument();
    expectSavedOnce();
  });

  it("shows no key and keeps the button off while the first key saves", async () => {
    setup({ value: "" });
    const save = defer<void>();
    setupUpdateSettingEndpoint({ status: 204, responseGate: save.promise });
    const generateButton = await findGenerateKeyButton();

    await userEvent.click(generateButton);
    await waitFor(() => expect(settingUpdates()).toHaveLength(1));
    expect(generateButton).toBeDisabled();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    save.resolve();
    await expectNewKeyDialog();
  });

  it("blocks both buttons of the confirmation while the new key saves", async () => {
    setup();
    const save = defer<void>();
    setupUpdateSettingEndpoint({ status: 204, responseGate: save.promise });

    await confirmRegenerate();
    await waitFor(() => expect(settingUpdates()).toHaveLength(1));
    const dialog = screen.getByRole("dialog", {
      name: "Regenerate embedding key?",
    });
    expect(
      within(dialog).getByRole("button", { name: "Regenerate" }),
    ).toBeDisabled();
    expect(
      within(dialog).getByRole("button", { name: "Cancel" }),
    ).toBeDisabled();

    save.resolve();
    await expectNewKeyDialog();
    expectSavedOnce();
  });

  it("shows one error and no key when saving fails", async () => {
    setup();
    setupUpdateSettingEndpoint({
      status: 500,
      body: { message: "Could not save key" },
    });
    await confirmRegenerate();
    expect(await screen.findAllByText("Could not save key")).toHaveLength(1);
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(settingUpdates()).toHaveLength(1);
    expect(screen.queryByDisplayValue(GENERATED_KEY)).not.toBeInTheDocument();
  });

  it("shows an error, saves nothing and shows no key when generation fails", async () => {
    setup({ value: "" });
    fetchMock.modifyRoute("generate-random-token", { response: 500 });
    await userEvent.click(await findGenerateKeyButton());
    expect(
      await screen.findByText("Error generating secret key."),
    ).toBeInTheDocument();
    expect(settingUpdates()).toHaveLength(0);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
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
