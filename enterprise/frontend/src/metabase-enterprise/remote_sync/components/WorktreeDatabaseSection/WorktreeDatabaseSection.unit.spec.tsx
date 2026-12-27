import userEvent from "@testing-library/user-event";

import {
  setupListSyncableDatabaseSchemasEndpoint,
  setupListSyncableDatabaseSchemasEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { RemoteSyncWorktreeDatabaseSectionProps } from "metabase/plugins";
import type {
  DatabaseLocalSettingAvailability,
  DatabaseSettings,
} from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { WorktreeDatabaseSection } from "./WorktreeDatabaseSection";

type UpdateDatabase = RemoteSyncWorktreeDatabaseSectionProps["updateDatabase"];

type SetupOpts = {
  settings?: DatabaseSettings;
  availability?: DatabaseLocalSettingAvailability;
  canManage?: boolean;
  schemasError?: string;
  updateDatabase?: UpdateDatabase;
};

const setup = ({
  settings = {},
  availability = { enabled: true },
  canManage = true,
  schemasError,
  updateDatabase = jest
    .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
    .mockResolvedValue(undefined),
}: SetupOpts = {}) => {
  const database = createMockDatabase({
    id: 1,
    settings,
    "can-manage": canManage,
  });
  if (schemasError != null) {
    setupListSyncableDatabaseSchemasEndpointError(database.id, schemasError);
  } else {
    setupListSyncableDatabaseSchemasEndpoint(database.id, [
      "public",
      "sandbox",
    ]);
  }
  renderWithProviders(
    <WorktreeDatabaseSection
      database={database}
      settingsAvailable={{
        "database-transform-remapping-enabled": availability,
      }}
      updateDatabase={updateDatabase}
    />,
  );
  return { updateDatabase };
};

const getToggle = () =>
  screen.getByRole("switch", { name: "Remap the target tables of transforms" });

const findSchemaSelect = () =>
  screen.findByRole("combobox", { name: "Schema for the new tables" });

describe("WorktreeDatabaseSection", () => {
  it("renders nothing when the database can't have the setting", () => {
    setup({
      availability: {
        enabled: false,
        reasons: [{ key: "driver-feature-missing", message: "No schemas" }],
      },
    });

    expect(
      screen.queryByTestId("worktree-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for people who can't manage the database", () => {
    setup({ canManage: false });

    expect(
      screen.queryByTestId("worktree-database-section"),
    ).not.toBeInTheDocument();
  });

  it("turns remapping on, with no schema to choose while it is off", async () => {
    const { updateDatabase } = setup();

    expect(getToggle()).not.toBeChecked();
    expect(
      screen.queryByText("Schema for the new tables"),
    ).not.toBeInTheDocument();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-remapping-enabled": true },
    });
  });

  it("saves the schema that is picked", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-remapping-enabled": true },
    });

    expect(
      screen.getByText("No table gets a remapping until you choose a schema."),
    ).toBeInTheDocument();
    await userEvent.click(await findSchemaSelect());
    await userEvent.click(
      await screen.findByRole("option", { name: "sandbox" }),
    );

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-remapping-schema": "sandbox" },
    });
  });

  it("saves the name of a schema that does not exist yet", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-remapping-enabled": true },
    });

    await userEvent.type(await findSchemaSelect(), "mb_dev");
    await userEvent.click(
      await screen.findByRole("option", { name: "Use mb_dev" }),
    );

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-remapping-schema": "mb_dev" },
    });
  });

  it("shows the saved schema", async () => {
    setup({
      settings: {
        "database-transform-remapping-enabled": true,
        "database-transform-remapping-schema": "mb_dev",
      },
    });

    expect(getToggle()).toBeChecked();
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("shows why the schemas could not be loaded, and keeps the saved one", async () => {
    setup({
      settings: {
        "database-transform-remapping-enabled": true,
        "database-transform-remapping-schema": "mb_dev",
      },
      schemasError: "No connection",
    });

    expect(await screen.findByText("No connection")).toBeInTheDocument();
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("shows why a change was not saved", async () => {
    setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue({ data: { message: "Not allowed" } }),
    });

    await userEvent.click(getToggle());

    expect(await screen.findByText("Not allowed")).toBeInTheDocument();
  });
});
