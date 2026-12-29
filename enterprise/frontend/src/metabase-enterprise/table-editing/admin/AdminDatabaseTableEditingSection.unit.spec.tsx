import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import type { DatabaseLocalSettingAvailability } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { DATABASE_TABLE_EDITING_SETTING } from "../settings";

import { AdminDatabaseTableEditingSection } from "./AdminDatabaseTableEditingSection";

type UpdateDatabase = Parameters<
  typeof AdminDatabaseTableEditingSection
>[0]["updateDatabase"];

const setup = (options: {
  driverSetting?: DatabaseLocalSettingAvailability;
  engine?: string;
  updateDatabase?: UpdateDatabase;
}) => {
  const {
    driverSetting = { enabled: true },
    engine = "h2",
    updateDatabase = () => Promise.resolve(),
  } = options;
  const mockDatabase = createMockDatabase({ engine });

  return renderWithProviders(
    <AdminDatabaseTableEditingSection
      database={mockDatabase}
      settingsAvailable={{
        [DATABASE_TABLE_EDITING_SETTING]: driverSetting,
      }}
      updateDatabase={updateDatabase}
    />,
    { withUndos: true },
  );
};

describe("AdminDatabaseTableEditingSection", () => {
  it.each(["postgres", "mysql"])(
    "should render for supported engine: %s",
    (engine) => {
      setup({ engine });
      expect(
        screen.getByTestId("database-table-editing-section"),
      ).toBeInTheDocument();
    },
  );

  it("should hide section for unsupported engines", () => {
    setup({ engine: "h2" });
    expect(
      screen.queryByTestId("database-table-editing-section"),
    ).not.toBeInTheDocument();
  });

  it("should render disabled toggle for specific disabled reasons", () => {
    setup({
      driverSetting: {
        enabled: false,
        reasons: [
          {
            key: "permissions/no-writable-table",
            message: "Database connection is read-only",
          },
        ],
      },
      engine: "postgres",
    });

    expect(
      screen.getByTestId("database-table-editing-section"),
    ).toBeInTheDocument();

    expect(screen.getByRole("switch")).toBeDisabled();
    expect(
      screen.getByText("Database connection is read-only"),
    ).toBeInTheDocument();
  });

  it("should render disabled toggle when database routing is the reason", () => {
    setup({
      driverSetting: {
        enabled: false,
        reasons: [
          {
            key: "setting/database-routing",
            message: "Table editing is not supported with database routing.",
          },
        ],
      },
      engine: "postgres",
    });

    expect(
      screen.getByTestId("database-table-editing-section"),
    ).toBeInTheDocument();
    expect(screen.getByRole("switch")).toBeDisabled();
  });

  it("should show a toast and no error in the section when the toggle is not saved", async () => {
    setup({
      engine: "postgres",
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue({ data: { message: "Not allowed" } }),
    });

    await userEvent.click(screen.getByRole("switch"));

    const toast = await screen.findByTestId("toast-undo");
    expect(within(toast).getByText("Not allowed")).toBeInTheDocument();
    expect(
      within(screen.getByTestId("database-table-editing-section")).queryByText(
        "Not allowed",
      ),
    ).not.toBeInTheDocument();
  });

  it("should hide section for other disabled reasons", () => {
    setup({
      driverSetting: {
        enabled: false,
        reasons: [
          {
            key: "driver-feature-missing",
            message: "The driver does not support table editing",
          },
        ],
      },
      engine: "mysql",
    });

    expect(
      screen.queryByTestId("database-table-editing-section"),
    ).not.toBeInTheDocument();
  });
});
