import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import type { RemoteSyncDatabaseSectionProps } from "metabase/plugins";
import type {
  DatabaseFeature,
  DatabaseLocalSettingAvailability,
  DatabaseSettings,
} from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { TableRemappingDatabaseSection } from "./TableRemappingDatabaseSection";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

type UpdateDatabase = RemoteSyncDatabaseSectionProps["updateDatabase"];

type SetupOpts = {
  settings?: DatabaseSettings;
  availability?: DatabaseLocalSettingAvailability | null;
  canManage?: boolean;
  isSample?: boolean;
  features?: DatabaseFeature[];
  updateDatabase?: UpdateDatabase;
};

const setup = ({
  settings = {},
  availability = { enabled: true },
  canManage = true,
  isSample = false,
  features = ["transforms/table", "schemas"],
  updateDatabase = jest
    .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
    .mockResolvedValue(undefined),
}: SetupOpts = {}) => {
  renderWithProviders(
    <TableRemappingDatabaseSection
      database={createMockDatabase({
        id: 1,
        settings,
        "can-manage": canManage,
        is_sample: isSample,
        features,
      })}
      settingsAvailable={
        availability != null
          ? { "database-table-remapping-enabled": availability }
          : undefined
      }
      updateDatabase={updateDatabase}
    />,
    { withUndos: true },
  );
  return { updateDatabase };
};

const getToggle = () =>
  screen.getByRole("switch", { name: "Run transforms in worktrees" });

describe("TableRemappingDatabaseSection", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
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

  it.each<{ missing: string; features: DatabaseFeature[] }>([
    { missing: "transforms", features: ["schemas"] },
    { missing: "schemas", features: ["transforms/table"] },
  ])("renders nothing for a driver without $missing", ({ features }) => {
    setup({ features });

    expect(
      screen.queryByTestId("table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("names the schema of the replacement tables", () => {
    setup();

    expect(screen.getByText("mb__isolation")).toBeInTheDocument();
  });

  it("turns remapping on", async () => {
    const { updateDatabase } = setup();

    expect(getToggle()).not.toBeChecked();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-table-remapping-enabled": true,
      },
    });
  });

  it("turns remapping off", async () => {
    const { updateDatabase } = setup({
      settings: {
        "database-table-remapping-enabled": true,
      },
    });

    expect(getToggle()).toBeChecked();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: {
        "database-table-remapping-enabled": false,
      },
    });
  });

  it.each([
    { saved: false, eventDetail: "on" },
    { saved: true, eventDetail: "off" },
  ])(
    "tracks that remapping was turned $eventDetail once the change is saved",
    async ({ saved, eventDetail }) => {
      setup({
        settings: { "database-table-remapping-enabled": saved },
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
      expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    },
  );

  it("doesn't track a change that was not saved", async () => {
    setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue(new Error("Oops")),
    });

    await userEvent.click(getToggle());

    expect(await screen.findByText("Oops")).toBeInTheDocument();
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("shows a toast when a change was not saved", async () => {
    setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue({ data: { message: "Not allowed" } }),
    });

    await userEvent.click(getToggle());

    expect(await screen.findByText("Not allowed")).toBeInTheDocument();
    expect(getToggle()).not.toBeChecked();
  });
});
