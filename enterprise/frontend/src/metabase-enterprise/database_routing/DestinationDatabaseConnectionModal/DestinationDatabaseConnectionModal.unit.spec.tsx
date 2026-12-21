import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDatabaseEndpoints,
  setupEnginesEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { postgresFormConfig } from "metabase/databases/components/DatabaseForm/tests/postgres-form-config.mock";
import { Route } from "metabase/router";
import { createMockDatabase } from "metabase-types/api/mocks";

import { DestinationDatabaseConnectionModal } from "./DestinationDatabaseConnectionModal";

const SETTING = "scan-only-used-field-values";
const DESTINATION_PATH = "path:/api/ee/database-routing/destination-database";

const PRIMARY_DATABASE = createMockDatabase({
  id: 1,
  engine: "postgres",
  details: {
    host: "localhost",
    dbname: "primary",
    user: "metabase",
    "let-user-control-scheduling": true,
  },
  is_full_sync: true,
  is_on_demand: false,
  settings: { [SETTING]: true },
});

const setup = async ({ destinationDatabaseId }: SetupOpts = {}) => {
  setupEnginesEndpoint({ postgres: postgresFormConfig });
  setupDatabaseEndpoints(PRIMARY_DATABASE);

  if (destinationDatabaseId == null) {
    fetchMock.post(DESTINATION_PATH, [createMockDatabase({ id: 9 })]);
  } else {
    setupDatabaseEndpoints({
      ...PRIMARY_DATABASE,
      id: destinationDatabaseId,
      name: "Destination",
    });
    fetchMock.put(`path:/api/database/${destinationDatabaseId}`, {});
  }

  const route =
    destinationDatabaseId == null
      ? "/admin/databases/1/destination-databases/create"
      : `/admin/databases/1/destination-databases/${destinationDatabaseId}`;
  const path =
    destinationDatabaseId == null
      ? "/admin/databases/:databaseId/destination-databases/create"
      : "/admin/databases/:databaseId/destination-databases/:destinationDatabaseId";

  renderWithProviders(
    <Route path={path} element={<DestinationDatabaseConnectionModal />} />,
    {
      withRouter: true,
      initialRoute: route,
      storeInitialState: createMockState(),
    },
  );

  await screen.findByTestId("database-form");
};

interface SetupOpts {
  destinationDatabaseId?: number;
}

const saveForm = async (method: "POST" | "PUT") => {
  const save = screen.getByRole("button", { name: /save/i });
  await waitFor(() => expect(save).toBeEnabled());
  await userEvent.click(save);
  await waitFor(() =>
    expect(fetchMock.callHistory.calls(/\/api\//, { method })).not.toHaveLength(
      0,
    ),
  );
};

const getLastBody = (method: "POST" | "PUT", url: RegExp): unknown =>
  JSON.parse(
    String(fetchMock.callHistory.lastCall(url, { method })?.options.body),
  );

describe("DestinationDatabaseConnectionModal settings", () => {
  it("does not submit the database settings when creating a destination database", async () => {
    await setup();
    const name = screen.getByLabelText(/display name/i);
    await userEvent.type(name, "dest");

    await saveForm("POST");

    const body = getLastBody("POST", /destination-database/);
    expect(body).toEqual({
      router_database_id: 1,
      destinations: [
        expect.not.objectContaining({ settings: expect.anything() }),
      ],
    });
  });

  it("submits the database settings when updating an existing destination database", async () => {
    await setup({ destinationDatabaseId: 7 });
    const name = screen.getByLabelText(/display name/i);
    await userEvent.type(name, " renamed");

    await saveForm("PUT");

    expect(getLastBody("PUT", /\/api\/database\/7/)).toEqual(
      expect.objectContaining({ settings: { [SETTING]: true } }),
    );
  });
});
