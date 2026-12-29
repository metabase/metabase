import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import type {
  DatabaseLocalSettingAvailability,
  DatabaseSettings,
} from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { TableRemappingDatabaseSection } from "./TableRemappingDatabaseSection";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

type UpdateDatabase = RemoteSyncDatabaseSectionProps["updateDatabase"];

type SetupOpts = {
  settings?: DatabaseSettings;
  availability?: DatabaseLocalSettingAvailability | null;
  canManage?: boolean;
  isSample?: boolean;
  updateDatabase?: UpdateDatabase;
};

const setup = ({
  settings = {},
  availability = { enabled: true },
  canManage = true,
  isSample = false,
  updateDatabase = jest
    .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
    .mockResolvedValue(undefined),
}: SetupOpts = {}) => {
  const getSection = (settings: DatabaseSettings) => (
    <TableRemappingDatabaseSection
      database={createMockDatabase({
        id: 1,
        settings,
        "can-manage": canManage,
        is_sample: isSample,
        features: ["transforms/table"],
      })}
      settingsAvailable={
        availability != null
          ? { "database-transform-table-remapping-enabled": availability }
          : undefined
      }
      updateDatabase={updateDatabase}
    />
  );
  const { rerender } = renderWithProviders(getSection(settings), {
    withUndos: true,
  });
  const setStoredSettings = (settings: DatabaseSettings) =>
    rerender(getSection(settings));
  return { updateDatabase, setStoredSettings };
};

const getToggle = () =>
  screen.getByRole("switch", { name: "Remap the target tables of transforms" });

const findSchemaInput = () =>
  screen.findByRole("textbox", { name: "Schema for replacement tables" });

describe("TableRemappingDatabaseSection", () => {
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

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

  it("turns remapping on, with no schema to enter while it is off", async () => {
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

  it.each([
    { saved: false, eventDetail: "on" },
    { saved: true, eventDetail: "off" },
  ])(
    "tracks that remapping was turned $eventDetail once the change is saved",
    async ({ saved, eventDetail }) => {
      setup({
        settings: { "database-transform-table-remapping-enabled": saved },
      });

      await userEvent.click(getToggle());

      await waitFor(() =>
        expect(trackSimpleEvent).toHaveBeenCalledWith({
          event: "remote_sync_table_remapping_toggled",
          event_detail: eventDetail,
          target_id: 1,
          triggered_from: "admin-settings-databases",
        }),
      );
    },
  );

  it("doesn't track a change that was not saved", async () => {
    setup({ updateDatabase: jest.fn().mockRejectedValue(new Error("Oops")) });

    await userEvent.click(getToggle());

    expect(await screen.findByText("Oops")).toBeInTheDocument();
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("shows the prefix that every schema has, with nothing after it by default", async () => {
    setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    expect(await findSchemaInput()).toHaveValue("");
    expect(screen.getByText("mb__isolation__")).toBeInTheDocument();
  });

  it("shows the part of the saved schema after the prefix", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb__isolation__dev",
      },
    });

    expect(getToggle()).toBeChecked();
    expect(await findSchemaInput()).toHaveValue("dev");
  });

  it("saves the schema with the prefix when the input loses focus", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    await userEvent.type(await findSchemaInput(), "dev_1");
    expect(updateDatabase).not.toHaveBeenCalled();
    await userEvent.tab();

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-transform-table-remapping-schema": "mb__isolation__dev_1",
      },
    });
  });

  it("saves a pasted name that already has the prefix with one prefix", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    await userEvent.click(await findSchemaInput());
    await userEvent.paste("mb__isolation__dev_1");
    await userEvent.tab();

    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-transform-table-remapping-schema": "mb__isolation__dev_1",
      },
    });
  });

  it("saves the prefix alone when the input is cleared", async () => {
    const { updateDatabase } = setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb__isolation__dev",
      },
    });

    await userEvent.clear(await findSchemaInput());
    await userEvent.tab();

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-transform-table-remapping-schema": "mb__isolation__",
      },
    });
  });

  it("doesn't save a schema that is not changed", async () => {
    const { updateDatabase } = setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb__isolation__dev",
      },
    });

    await userEvent.click(await findSchemaInput());
    await userEvent.tab();

    expect(updateDatabase).not.toHaveBeenCalled();
  });

  it("refuses characters that a schema for replacement tables can't have", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    await userEvent.type(await findSchemaInput(), "a-b");
    await userEvent.tab();

    expect(
      screen.getByText("Use only letters, digits, and underscores."),
    ).toBeInTheDocument();
    expect(updateDatabase).not.toHaveBeenCalled();
  });

  it("saves the longest name that a schema can have, and refuses a longer one", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });
    const longestSuffix = "a".repeat(48);

    await userEvent.click(await findSchemaInput());
    await userEvent.paste(longestSuffix);
    await userEvent.tab();
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-transform-table-remapping-schema": `mb__isolation__${longestSuffix}`,
      },
    });

    await userEvent.click(await findSchemaInput());
    await userEvent.paste("a");
    await userEvent.tab();
    expect(screen.getByText("Use at most 48 characters.")).toBeInTheDocument();
    expect(updateDatabase).toHaveBeenCalledTimes(1);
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

  it("shows nothing after the prefix for a saved schema without the prefix", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "public",
      },
    });

    expect(await findSchemaInput()).toHaveValue("");
  });

  it("shows the new saved schema when the saved schema changes", async () => {
    const { setStoredSettings } = setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb__isolation__dev",
      },
    });
    expect(await findSchemaInput()).toHaveValue("dev");

    setStoredSettings({
      "database-transform-table-remapping-enabled": true,
      "database-transform-table-remapping-schema": "mb__isolation__prod",
    });

    expect(await findSchemaInput()).toHaveValue("prod");
  });
});
