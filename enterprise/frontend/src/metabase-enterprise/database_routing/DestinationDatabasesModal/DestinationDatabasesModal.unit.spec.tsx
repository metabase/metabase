import {
  setupDatabaseEndpoints,
  setupDatabaseListEndpoint,
  setupDatabaseListEndpointError,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { createMockDatabase, createMockUser } from "metabase-types/api/mocks";

import { DestinationDatabasesModal } from "./DestinationDatabasesModal";

const ROUTER_DATABASE_ID = 1;
const LIST_ERROR = "Could not list the destination databases";

interface SetupOpts {
  /** Hold the list of destination databases until the test releases it. */
  holdList?: boolean;
  listFails?: boolean;
}

const setup = ({ holdList = false, listFails = false }: SetupOpts = {}) => {
  const destinationDatabase = createMockDatabase({
    id: 2,
    name: "Replica",
    router_database_id: ROUTER_DATABASE_ID,
  });
  setupDatabaseEndpoints(destinationDatabase);
  const heldList = defer<void>();
  if (listFails) {
    setupDatabaseListEndpointError({
      status: 500,
      body: { message: LIST_ERROR },
    });
  } else {
    setupDatabaseListEndpoint([destinationDatabase], {
      responseGate: holdList ? heldList.promise : undefined,
    });
  }

  renderWithProviders(
    <Route
      path="/admin/databases/:databaseId/db-routing/destination-databases"
      element={<DestinationDatabasesModal />}
    />,
    {
      withRouter: true,
      initialRoute: `/admin/databases/${ROUTER_DATABASE_ID}/db-routing/destination-databases`,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );

  return { releaseList: () => heldList.resolve() };
};

describe("DestinationDatabasesModal", () => {
  it("should list the destination databases of the router database", async () => {
    setup();

    expect(await screen.findByText("Replica")).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("should show a loader, not an empty list, until the destination databases have loaded", async () => {
    const { releaseList } = setup({ holdList: true });

    expect(await screen.findByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      screen.queryByText("No destination databases added yet"),
    ).not.toBeInTheDocument();

    releaseList();

    expect(await screen.findByText("Replica")).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("should show the error, not an empty list, when the destination databases can't be listed", async () => {
    setup({ listFails: true });

    expect(await screen.findByText(LIST_ERROR)).toBeInTheDocument();
    expect(
      screen.queryByText("No destination databases added yet"),
    ).not.toBeInTheDocument();
  });
});
