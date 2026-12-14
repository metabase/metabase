import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { createMockSettingsState, createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import * as Urls from "metabase/urls";
import type { DataTestDatabaseRefusal } from "metabase-types/api";
import {
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DataTestRunSection } from "./DataTestRunSection";

const DATABASE_ID = 7;

const NO_WRITABLE_CONNECTION: DataTestDatabaseRefusal = {
  message: "Data tests on this database require a writable connection.",
  "error-code": "transform-test.shared-write-login",
  "database-id": DATABASE_ID,
};

const ROUTING: DataTestDatabaseRefusal = {
  message: "Data tests can't run on a database that uses database routing.",
  "error-code": "transform-test.routing-database",
  "database-id": DATABASE_ID,
};

type SetupOpts = {
  databaseRefusal: DataTestDatabaseRefusal | null;
  isAdmin: boolean;
  hasWritableConnectionFeature?: boolean;
};

function setup({
  databaseRefusal,
  isAdmin,
  hasWritableConnectionFeature = true,
}: SetupOpts) {
  setupDatabaseEndpoints(
    createMockDatabase({ id: DATABASE_ID, name: "Analytics" }),
  );
  renderWithProviders(
    <DataTestRunSection
      lastRun={null}
      databaseRefusal={databaseRefusal}
      description=""
      runsUrl="/runs"
      runButton={null}
      testType="transform"
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: createMockSettingsState({
          "token-features": createMockTokenFeatures({
            writable_connection: hasWritableConnectionFeature,
          }),
        }),
      }),
    },
  );
}

describe("DataTestRunSection", () => {
  it("links an admin to the database's writable connection, naming the database, when the database has none", async () => {
    setup({ databaseRefusal: NO_WRITABLE_CONNECTION, isAdmin: true });

    await waitFor(() =>
      expect(
        screen.getByTestId("data-test-database-refusal"),
      ).toHaveTextContent(
        `${NO_WRITABLE_CONNECTION.message} Set up a writable connection for Analytics.`,
      ),
    );
    expect(
      screen.getByRole("link", { name: "Set up a writable connection" }),
    ).toHaveAttribute("href", Urls.editDatabaseWritableConnection(DATABASE_ID));
  });

  it("does not link to the writable connection when the plan doesn't include writable connections", () => {
    setup({
      databaseRefusal: NO_WRITABLE_CONNECTION,
      isAdmin: true,
      hasWritableConnectionFeature: false,
    });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      NO_WRITABLE_CONNECTION.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it("does not link a user who isn't an admin to the database", () => {
    setup({ databaseRefusal: NO_WRITABLE_CONNECTION, isAdmin: false });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      NO_WRITABLE_CONNECTION.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it("does not link to the writable connection for a refusal it can't fix", () => {
    setup({ databaseRefusal: ROUTING, isAdmin: true });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      ROUTING.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it("shows no refusal when the database allows runs", () => {
    setup({ databaseRefusal: null, isAdmin: true });

    expect(
      screen.queryByTestId("data-test-database-refusal"),
    ).not.toBeInTheDocument();
  });
});
