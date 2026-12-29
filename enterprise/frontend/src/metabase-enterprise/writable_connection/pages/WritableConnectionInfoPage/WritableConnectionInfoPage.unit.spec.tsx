import {
  setupEnginesEndpoint,
  setupGetDatabaseEndpoint,
} from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { TEST_ENGINES } from "metabase/databases/components/DatabaseForm/tests/setup";
import { Route } from "metabase/router";
import type { Database } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { WritableConnectionInfoPage } from "./WritableConnectionInfoPage";

interface SetupOpts {
  /** The page opens on the first database. */
  databases: Database[];
}

const setup = ({ databases }: SetupOpts) => {
  setupEnginesEndpoint(TEST_ENGINES);
  databases.forEach((database) => setupGetDatabaseEndpoint(database));

  const { router } = renderWithProviders(
    <Route
      path="/admin/databases/:databaseId/write-data"
      element={<WritableConnectionInfoPage />}
    />,
    {
      withRouter: true,
      initialRoute: getPagePath(databases[0]),
    },
  );

  return {
    openPageOf: (database: Database) =>
      act(() => router?.navigate(getPagePath(database))),
  };
};

const getPagePath = (database: Database) =>
  `/admin/databases/${database.id}/write-data`;

describe("WritableConnectionInfoPage", () => {
  it("shows the writable connection of the database that the route names after a move from another database", async () => {
    const firstDatabase = createMockDatabase({
      id: 1,
      engine: "h2",
      details: { db: "file:/main-one" },
      write_data_details: { db: "file:/write-one" },
    });
    const secondDatabase = createMockDatabase({
      id: 2,
      engine: "h2",
      details: { db: "file:/main-two" },
      write_data_details: { db: "file:/write-two" },
    });
    const { openPageOf } = setup({
      databases: [firstDatabase, secondDatabase],
    });
    expect(await screen.findByLabelText(/Connection String/)).toHaveValue(
      "file:/write-one",
    );

    openPageOf(secondDatabase);

    await waitFor(() =>
      expect(screen.getByLabelText(/Connection String/)).toHaveValue(
        "file:/write-two",
      ),
    );
  });
});
