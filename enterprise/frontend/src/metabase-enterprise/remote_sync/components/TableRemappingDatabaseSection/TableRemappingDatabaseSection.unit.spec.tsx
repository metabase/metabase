import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import type {
  DatabaseLocalSettingAvailability,
  DatabaseSettings,
  SchemaName,
} from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { TableRemappingDatabaseSection } from "./TableRemappingDatabaseSection";

type UpdateDatabase = RemoteSyncDatabaseSectionProps["updateDatabase"];

type SetupOpts = {
  settings?: DatabaseSettings;
  availability?: DatabaseLocalSettingAvailability | null;
  canManage?: boolean;
  isSample?: boolean;
  syncableSchemas?: SchemaName[];
  updateDatabase?: UpdateDatabase;
};

const setup = ({
  settings = {},
  availability = { enabled: true },
  canManage = true,
  isSample = false,
  syncableSchemas = ["public", "sandbox"],
  updateDatabase = jest
    .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
    .mockResolvedValue(undefined),
}: SetupOpts = {}) => {
  const database = createMockDatabase({
    id: 1,
    settings,
    "can-manage": canManage,
    is_sample: isSample,
    features: ["transforms/table"],
  });
  renderWithProviders(
    <TableRemappingDatabaseSection
      database={database}
      settingsAvailable={
        availability != null
          ? { "database-transform-table-remapping-enabled": availability }
          : undefined
      }
      syncableSchemas={syncableSchemas}
      updateDatabase={updateDatabase}
    />,
    { withUndos: true },
  );
  return { updateDatabase };
};

const getToggle = () =>
  screen.getByRole("switch", { name: "Remap the target tables of transforms" });

const findSchemaSelect = () =>
  screen.findByRole("combobox", { name: "Schema for replacement tables" });

describe("TableRemappingDatabaseSection", () => {
  it("renders nothing when the database can't have the setting", () => {
    setup({
      availability: {
        enabled: false,
        reasons: [{ key: "driver-feature-missing", message: "No schemas" }],
      },
    });

    expect(
      screen.queryByTestId("table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing until it is known whether the database can have the setting", () => {
    setup({ availability: null });

    expect(
      screen.queryByTestId("table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for people who can't manage the database", () => {
    setup({ canManage: false });

    expect(
      screen.queryByTestId("table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for a database that can't run transforms", () => {
    setup({ isSample: true });

    expect(
      screen.queryByTestId("table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("turns remapping on, with no schema to select while it is off", async () => {
    const { updateDatabase } = setup();

    expect(getToggle()).not.toBeChecked();
    expect(
      screen.queryByText("Schema for replacement tables"),
    ).not.toBeInTheDocument();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-enabled": true },
    });
  });

  it("turns remapping off", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    expect(getToggle()).toBeChecked();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-enabled": false },
    });
  });

  it("asks for a schema when the stored one is blank", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": " ",
      },
    });

    expect(
      await screen.findByText(
        "Transforms can't run in worktrees until you select a schema.",
      ),
    ).toBeInTheDocument();
  });

  it("saves the schema that is picked", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    await userEvent.click(await findSchemaSelect());
    await userEvent.click(await screen.findByText("sandbox"));

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-schema": "sandbox" },
    });
  });

  it("clears the saved schema", async () => {
    const { updateDatabase } = setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "sandbox",
      },
    });

    expect(await findSchemaSelect()).toHaveValue("sandbox");
    await userEvent.click(screen.getByLabelText("Clear"));

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-schema": null },
    });
  });

  it("offers no way to clear a schema that is not chosen", async () => {
    setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    expect(await findSchemaSelect()).toHaveValue("");
    expect(screen.queryByLabelText("Clear")).not.toBeInTheDocument();
  });

  it("shows the saved schema, also when the database doesn't list it", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb_dev",
      },
    });

    expect(getToggle()).toBeChecked();
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("shows a toast and no error in the section when a change was not saved", async () => {
    setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue({ data: { message: "Not allowed" } }),
    });

    await userEvent.click(getToggle());

    const toast = await screen.findByTestId("toast-undo");
    expect(within(toast).getByText("Not allowed")).toBeInTheDocument();
    expect(
      within(
        screen.getByTestId("table-remapping-database-section"),
      ).queryByText("Not allowed"),
    ).not.toBeInTheDocument();
    expect(getToggle()).not.toBeChecked();
  });
});
