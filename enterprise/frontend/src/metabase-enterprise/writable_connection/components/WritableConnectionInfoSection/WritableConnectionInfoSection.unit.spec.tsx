import userEvent from "@testing-library/user-event";

import {
  setupDatabaseEndpoints,
  setupUpdateDatabaseEndpointError,
} from "__support__/server-mocks/database";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { Database } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { WritableConnectionInfoSection } from "./WritableConnectionInfoSection";

interface SetupOpts {
  database?: Database;
  updateFails?: boolean;
}

function setup({
  database = createMockDatabase(),
  updateFails = false,
}: SetupOpts = {}) {
  if (updateFails) {
    // the first matching route answers, so this comes before the update route of `setupDatabaseEndpoints`
    setupUpdateDatabaseEndpointError(database.id);
  }
  setupDatabaseEndpoints(database);
  renderWithProviders(<WritableConnectionInfoSection database={database} />, {
    withUndos: true,
  });
}

describe("WritableConnectionInfoSection", () => {
  it("should not render for a non-modifiable database (attached DWH)", () => {
    setup({ database: createMockDatabase({ is_attached_dwh: true }) });

    expect(
      screen.queryByTestId("writable-connection-info-section"),
    ).not.toBeInTheDocument();
  });

  it("should render for a modifiable database", () => {
    setup({ database: createMockDatabase({ is_attached_dwh: false }) });

    expect(
      screen.getByTestId("writable-connection-info-section"),
    ).toBeInTheDocument();
  });

  it("should show a warning when database routing is enabled", () => {
    setup({
      database: createMockDatabase({
        router_user_attribute: "some_attribute",
      }),
    });

    expect(
      screen.getByText(
        "Writable connection can't be enabled when Database Routing is enabled.",
      ),
    ).toBeInTheDocument();
  });

  it("should not show a warning when database routing is not enabled", () => {
    setup({
      database: createMockDatabase({ router_user_attribute: null }),
    });

    expect(
      screen.queryByText(
        "Writable connection can't be enabled when Database Routing is enabled.",
      ),
    ).not.toBeInTheDocument();
  });

  it("should show a toast when the connection could not be removed", async () => {
    setup({
      database: createMockDatabase({
        write_data_details: { host: "localhost" },
      }),
      updateFails: true,
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Remove writable connection" }),
    );
    await userEvent.click(
      within(screen.getByRole("dialog")).getByRole("button", {
        name: "Remove",
      }),
    );

    expect(
      await screen.findByText("Couldn't update the database"),
    ).toBeInTheDocument();
  });
});
