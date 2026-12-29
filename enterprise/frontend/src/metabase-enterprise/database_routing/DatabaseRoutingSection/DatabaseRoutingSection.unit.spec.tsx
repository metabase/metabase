import userEvent from "@testing-library/user-event";

import {
  findRequests,
  setupRouterDatabaseStoreEndpoints,
} from "__support__/server-mocks";
import { createMockSettingsState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { useGetDatabaseQuery } from "metabase/api";
import type { DatabaseRoutingSectionProps } from "metabase/plugins";
import { defer } from "metabase/utils/promise";
import type {
  AnonymouslyReachableEntity,
  Database,
  DatabaseAnonymousReach,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockDatabaseAnonymousReach,
  createMockEngine,
  createMockEngines,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import { DatabaseRoutingSection } from "./DatabaseRoutingSection";

const ROUTER_UPDATE_ERROR = "Could not update database routing";

const routingCapableDatabase = (overrides: Partial<Database> = {}): Database =>
  createMockDatabase({
    engine: "postgres",
    features: ["database-routing"],
    ...overrides,
  });

const routedDatabase = (overrides: Partial<Database> = {}): Database =>
  routingCapableDatabase({ router_user_attribute: "cool_guy", ...overrides });

const reachingEntity = (
  overrides: Partial<AnonymouslyReachableEntity> = {},
): AnonymouslyReachableEntity => ({
  id: 11,
  model: "dashboard",
  name: "Quarterly revenue",
  surfaces: ["public-link"],
  reaches_indirectly: false,
  ...overrides,
});

/** `data` is capped server-side; `total` is not. */
const reachServing = (
  data: AnonymouslyReachableEntity[],
  total: number = data.length,
): DatabaseAnonymousReach => ({ total, data });

const reachingEntities = (count: number): AnonymouslyReachableEntity[] =>
  Array.from({ length: count }, (_unused, index) =>
    reachingEntity({ id: index + 1, name: `Published thing ${index + 1}` }),
  );

const QUESTION = "Keep serving anonymous visitors?";

const findQuestion = () => screen.findByRole("dialog", { name: QUESTION });
const queryQuestion = () => screen.queryByRole("dialog", { name: QUESTION });

const answerQuestion = async (
  answer: "Keep serving them" | "Stop serving them",
) =>
  userEvent.click(
    within(await findQuestion()).getByRole("button", { name: answer }),
  );

const enableRoutingAndAnswer = async (
  answer: "Keep serving them" | "Stop serving them",
) => {
  await userEvent.click(screen.getByLabelText("Enable database routing"));
  await answerQuestion(answer);
};

const pickUserAttribute = async (attribute: string) => {
  await userEvent.click(await screen.findByTestId("db-routing-user-attribute"));
  await userEvent.click(await screen.findByRole("option", { name: attribute }));
};

const ENGINES = createMockEngines({
  "bigquery-cloud-sdk": createMockEngine({
    "driver-name": "Big Query",
    "extra-info": {
      "db-routing-info": {
        text: "custom db routing info.",
      },
    },
  }),
});

/** Shows the database as the cache has it, the way the database page does. */
function CachedDatabaseRoutingSection({
  database,
  ...props
}: DatabaseRoutingSectionProps) {
  const { data = database } = useGetDatabaseQuery({ id: database.id });

  return <DatabaseRoutingSection database={data} {...props} />;
}

interface SetupOpts {
  database?: Database;
  isAdmin?: boolean;
  routerUpdateStatus?: number;
  /** Hold the answer to the router update until the test releases it. */
  holdRouterUpdate?: boolean;
  anonymouslyReachable?: boolean;
  reach?: DatabaseAnonymousReach;
}

const setup = async ({
  database = createMockDatabase(),
  isAdmin = true,
  routerUpdateStatus = 200,
  holdRouterUpdate = false,
  anonymouslyReachable = false,
  reach,
}: SetupOpts = {}) => {
  const anonymousReach =
    reach ??
    createMockDatabaseAnonymousReach(
      anonymouslyReachable ? reachServing([reachingEntity()]) : undefined,
    );
  const heldRouterUpdate = defer<void>();
  setupRouterDatabaseStoreEndpoints(database, {
    responseGate: holdRouterUpdate ? heldRouterUpdate.promise : undefined,
    error:
      routerUpdateStatus === 200
        ? undefined
        : { status: routerUpdateStatus, message: ROUTER_UPDATE_ERROR },
  });

  // The page loads these for admins only.
  const adminProps = isAdmin
    ? {
        userAttributes: ["cool_guy", "boss_gal"],
        transforms: [],
        anonymousReach,
      }
    : {};

  const utils = renderWithProviders(
    <CachedDatabaseRoutingSection
      database={database}
      engines={ENGINES}
      destinationDatabases={[]}
      {...adminProps}
    />,
    {
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: createMockSettingsState(createMockSettings()),
      },
      withUndos: true,
    },
  );
  // an optimistic update needs the database in the cache
  await waitForRequestsToSettle();

  return { ...utils, releaseRouterUpdate: () => heldRouterUpdate.resolve() };
};

describe("DatabaseRoutingSection", () => {
  it("should render DatabaseRoutingSection", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        features: ["database-routing"],
      }),
    });

    expect(screen.getByText("Database routing")).toBeInTheDocument();
    expect(
      screen.getByText(
        "When someone views a question using data from this database, Metabase will send the queries to the destination database set by the person's user attribute. Each destination database must have identical schemas.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Enable database routing")).toBeInTheDocument();
    expect(screen.getByLabelText("Enable database routing")).toBeEnabled();
  });

  it("should render DatabaseRoutingSection with custom db_routing_info", async () => {
    await setup({
      database: createMockDatabase({
        engine: "bigquery-cloud-sdk",
        features: ["database-routing"],
      }),
    });

    expect(screen.getByText("Database routing")).toBeInTheDocument();
    expect(
      await screen.findByText("custom db routing info."),
    ).toBeInTheDocument();
    expect(screen.getByText("Enable database routing")).toBeInTheDocument();
    expect(screen.getByLabelText("Enable database routing")).toBeEnabled();
  });

  it("should hide section if database is attached DWH", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        is_attached_dwh: true,
        features: ["database-routing"],
      }),
    });

    expect(screen.queryByText("Database routing")).not.toBeInTheDocument();
  });

  it("should hide section if database is sample", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        is_sample: true,
        features: ["database-routing"],
      }),
    });

    expect(screen.queryByText("Database routing")).not.toBeInTheDocument();
  });

  it("should hide section if database routing is not supported by the db engine", async () => {
    await setup({
      database: createMockDatabase({ engine: "clickhouse", features: [] }),
    });
    expect(screen.queryByText("Database routing")).not.toBeInTheDocument();
  });

  it("should let a non-admin with database management permission view but not change routing settings", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        features: ["database-routing"],
        router_user_attribute: "cool_guy",
      }),
      isAdmin: false,
    });

    expect(screen.getByText("Database routing")).toBeInTheDocument();
    expect(screen.getByLabelText("Enable database routing")).toBeDisabled();
    expect(
      await screen.findByTestId("db-routing-user-attribute"),
    ).toBeDisabled();
    expect(screen.queryByRole("link", { name: /Add/ })).not.toBeInTheDocument();
  });

  it("should let an admin change routing settings", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        features: ["database-routing"],
        router_user_attribute: "cool_guy",
      }),
    });

    expect(screen.getByLabelText("Enable database routing")).toBeEnabled();
    expect(
      await screen.findByTestId("db-routing-user-attribute"),
    ).toBeEnabled();
    expect(screen.getByRole("link", { name: /Add/ })).toBeInTheDocument();
  });

  it("should show a warning when writable connection is enabled", async () => {
    await setup({
      database: createMockDatabase({
        engine: "postgres",
        features: ["database-routing"],
        write_data_details: { host: "localhost" },
      }),
    });

    expect(
      screen.getByText(
        "Database routing can't be enabled when a Writable Connection is enabled.",
      ),
    ).toBeInTheDocument();
  });

  it("should not claim success when saving the user attribute fails", async () => {
    await setup({ database: routedDatabase(), routerUpdateStatus: 400 });

    await userEvent.click(
      await screen.findByTestId("db-routing-user-attribute"),
    );
    await userEvent.click(
      await screen.findByRole("option", { name: "boss_gal" }),
    );

    const toast = await screen.findByTestId("toast-undo");
    expect(within(toast).getByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();
    expect(
      within(screen.getByTestId("database-routing-section")).queryByText(
        ROUTER_UPDATE_ERROR,
      ),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("Database routing updated"),
    ).not.toBeInTheDocument();
  });

  it("should show the stored user attribute again when saving another one fails", async () => {
    await setup({ database: routedDatabase(), routerUpdateStatus: 400 });

    await pickUserAttribute("boss_gal");

    expect(await screen.findByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();
    expect(screen.getByTestId("db-routing-user-attribute")).toHaveValue(
      "cool_guy",
    );
  });

  it("should send nothing when routing is switched off before anything is stored", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
    });

    await userEvent.click(screen.getByLabelText("Enable database routing"));
    await userEvent.click(screen.getByLabelText("Enable database routing"));
    await waitForRequestsToSettle();

    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should confirm switching stored routing off with a toast", async () => {
    await setup({ database: routedDatabase() });

    await userEvent.click(screen.getByLabelText("Enable database routing"));

    expect(
      await screen.findByText("Database routing disabled"),
    ).toBeInTheDocument();
  });

  it("should not claim routing was disabled when the request fails", async () => {
    await setup({ database: routedDatabase(), routerUpdateStatus: 400 });

    await userEvent.click(screen.getByLabelText("Enable database routing"));
    await waitFor(async () =>
      expect(await findRequests("PUT")).toHaveLength(1),
    );
    await waitForRequestsToSettle();

    expect(
      screen.queryByText("Database routing disabled"),
    ).not.toBeInTheDocument();
  });
});

describe("DatabaseRoutingSection anonymous reachability warning", () => {
  const HAVE_STOPPED = "This database has stopped serving anonymous visitors";
  const REMEDY = "To start serving them again, allow anonymous access below.";

  const findWarning = () => screen.findByRole("alert", { name: HAVE_STOPPED });
  const queryWarning = () =>
    screen.queryByRole("alert", { name: HAVE_STOPPED });

  it("should say it has already stopped serving them, and name the remedy", async () => {
    await setup({ database: routedDatabase(), anonymouslyReachable: true });

    const warning = await findWarning();
    expect(warning).toHaveTextContent(REMEDY);
    expect(within(warning).getByLabelText("warning icon")).toBeInTheDocument();
  });

  it("should not warn about a database whose routing has only just been switched on", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Stop serving them");

    expect(screen.queryAllByRole("alert")).toHaveLength(0);
  });

  it("should render no alert at all when nothing anonymous reaches the database", async () => {
    await setup({
      database: routedDatabase(),
      anonymouslyReachable: false,
    });

    expect(screen.queryAllByRole("alert")).toHaveLength(0);
  });

  it("should not claim anything is broken once anonymous access is granted", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: true }),
      anonymouslyReachable: true,
    });

    expect(queryWarning()).not.toBeInTheDocument();
  });

  it("should not warn while the section is collapsed", async () => {
    await setup({ database: routedDatabase(), anonymouslyReachable: true });

    expect(await findWarning()).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("chevronup icon"));

    expect(queryWarning()).not.toBeInTheDocument();
  });
});

describe("DatabaseRoutingSection anonymous access grant", () => {
  it("should render the grant as an unchecked toggle when it is not granted", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: false }),
    });

    expect(
      await screen.findByLabelText("Allow anonymous access"),
    ).not.toBeChecked();
  });

  it("should render the grant as a checked toggle when it is granted", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: true }),
    });

    expect(
      await screen.findByLabelText("Allow anonymous access"),
    ).toBeChecked();
  });

  it("should grant anonymous access alongside the stored user attribute", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: false }),
    });

    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );

    const puts = await findRequests("PUT");
    const [{ url, body }] = puts.slice(-1);
    expect(url).toMatch(/\/api\/ee\/database-routing\/router-database\/\d+$/);
    expect(body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: true,
    });
  });

  it("should revoke anonymous access", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: true }),
    });

    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );

    const puts = await findRequests("PUT");
    const [{ body }] = puts.slice(-1);
    expect(body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
  });

  it("should confirm a successful change with a toast", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: false }),
    });

    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );

    expect(
      await screen.findByText("Anonymous access allowed"),
    ).toBeInTheDocument();
  });

  it("should not claim success when the request fails", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: false }),
      routerUpdateStatus: 400,
    });

    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );

    expect(await screen.findByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();
    expect(
      screen.queryByText("Anonymous access allowed"),
    ).not.toBeInTheDocument();
  });

  it("should not let a non-admin change the grant", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: true }),
      isAdmin: false,
    });

    expect(
      await screen.findByLabelText("Allow anonymous access"),
    ).toBeDisabled();
  });

  it("should disable the grant until routing is stored, on a database that was never asked about", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: false,
    });

    await userEvent.click(screen.getByLabelText("Enable database routing"));

    expect(
      await screen.findByLabelText("Allow anonymous access"),
    ).toBeDisabled();
  });
});

describe("DatabaseRoutingSection anonymous access question at the toggle", () => {
  it("should ask before sending anything when routing is switched on for a reachable database", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await userEvent.click(screen.getByLabelText("Enable database routing"));

    expect(await findQuestion()).toBeInTheDocument();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should return the toggle to off and send nothing when the question is cancelled", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await userEvent.click(screen.getByLabelText("Enable database routing"));
    await userEvent.click(
      within(await findQuestion()).getByRole("button", { name: "Cancel" }),
    );

    expect(queryQuestion()).not.toBeInTheDocument();
    expect(screen.getByLabelText("Enable database routing")).not.toBeChecked();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should send the answer and the user attribute as one request", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: true,
    });
  });

  it("should show the pending answer on the Allow anonymous access switch", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");

    const grant = await screen.findByLabelText("Allow anonymous access");
    expect(grant).toBeChecked();
    expect(grant).toBeEnabled();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should discard the pending answer when routing is switched back off", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });
    const routingToggle = screen.getByLabelText("Enable database routing");

    await userEvent.click(routingToggle);
    await answerQuestion("Keep serving them");
    await userEvent.click(routingToggle);
    await userEvent.click(routingToggle);

    expect(screen.getByLabelText("Allow anonymous access")).not.toBeChecked();
    expect(await findQuestion()).toBeInTheDocument();
  });

  it("should send a declined answer explicitly, rather than leaving it to the default", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Stop serving them");
    await pickUserAttribute("cool_guy");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
  });

  it("should change nothing server-side when the admin answers and then leaves", async () => {
    const { unmount } = await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    unmount();

    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should let the admin revise the pending answer on the switch without sending it", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await userEvent.click(screen.getByLabelText("Allow anonymous access"));
    await pickUserAttribute("cool_guy");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
  });

  it("should not ask about a database nothing anonymous reaches", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: false,
    });

    await userEvent.click(screen.getByLabelText("Enable database routing"));
    await pickUserAttribute("cool_guy");

    expect(queryQuestion()).not.toBeInTheDocument();
    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({ user_attribute: "cool_guy" });
  });

  it("should not re-send the answer once the router already carries it", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");
    expect(
      await screen.findByText("Database routing enabled"),
    ).toBeInTheDocument();
    await pickUserAttribute("boss_gal");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(2);
    expect(puts[1].body).toEqual({ user_attribute: "boss_gal" });
  });

  it("should keep the answer for a retry when the combined request fails", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
      routerUpdateStatus: 400,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");
    expect(await screen.findByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();

    await pickUserAttribute("boss_gal");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(2);
    expect(puts[1].body).toEqual({
      user_attribute: "boss_gal",
      anonymous_access_granted: true,
    });
    expect(queryQuestion()).not.toBeInTheDocument();
  });

  it("should ask when the attribute is reached through the chevron, not the toggle", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await userEvent.click(screen.getByLabelText("chevrondown icon"));
    expect(queryQuestion()).not.toBeInTheDocument();

    await pickUserAttribute("cool_guy");

    expect(await findQuestion()).toBeInTheDocument();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should store the chevron-reached attribute and the answer as one request", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await userEvent.click(screen.getByLabelText("chevrondown icon"));
    await pickUserAttribute("cool_guy");
    await answerQuestion("Keep serving them");

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: true,
    });
  });

  it("should send nothing when the chevron-reached question is cancelled", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await userEvent.click(screen.getByLabelText("chevrondown icon"));
    await pickUserAttribute("cool_guy");
    await userEvent.click(
      within(await findQuestion()).getByRole("button", { name: "Cancel" }),
    );

    expect(queryQuestion()).not.toBeInTheDocument();
    // still expanded
    expect(screen.getByLabelText("Allow anonymous access")).toBeInTheDocument();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should not write to a database that has no router when the toggle goes back off", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });
    const routingToggle = screen.getByLabelText("Enable database routing");

    await enableRoutingAndAnswer("Keep serving them");
    await userEvent.click(routingToggle);

    expect(routingToggle).not.toBeChecked();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should still turn a stored router off", async () => {
    await setup({ database: routedDatabase(), anonymouslyReachable: true });

    await userEvent.click(
      await screen.findByLabelText("Enable database routing"),
    );

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({ user_attribute: null });
    expect(
      await screen.findByText("Database routing disabled"),
    ).toBeInTheDocument();
  });

  it("should not claim routing was enabled when the combined request fails", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
      routerUpdateStatus: 400,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");

    expect(await screen.findByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();
    expect(
      screen.queryByText("Database routing enabled"),
    ).not.toBeInTheDocument();
  });

  it("should send a grant change made before the stored attribute has arrived", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");

    await userEvent.click(screen.getByLabelText("Allow anonymous access"));
    await userEvent.click(
      within(
        await screen.findByRole("dialog", {
          name: "Stop serving anonymous visitors?",
        }),
      ).getByRole("button", { name: "Stop serving them" }),
    );

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(2);
    expect(puts[1].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
    expect(screen.getByLabelText("Allow anonymous access")).not.toBeChecked();
  });

  it("should keep showing a grant it just saved while the prop still lags", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Stop serving them");
    await pickUserAttribute("cool_guy");

    const grant = screen.getByLabelText("Allow anonymous access");
    await userEvent.click(grant);

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(2);
    expect(puts[1].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: true,
    });
    expect(grant).toBeChecked();
  });
});

describe("DatabaseRoutingSection confirmation before revoking anonymous access", () => {
  const CONFIRMATION = "Stop serving anonymous visitors?";

  const findConfirmation = () =>
    screen.findByRole("dialog", { name: CONFIRMATION });
  const queryConfirmation = () =>
    screen.queryByRole("dialog", { name: CONFIRMATION });

  const grantedDatabase = (overrides: Partial<Database> = {}) =>
    routedDatabase({ router_anonymous_access_granted: true, ...overrides });

  const revokeAnonymousAccess = async () =>
    userEvent.click(await screen.findByLabelText("Allow anonymous access"));

  const confirmRevoke = async () =>
    userEvent.click(
      within(await findConfirmation()).getByRole("button", {
        name: "Stop serving them",
      }),
    );

  it("should ask before sending anything when the grant is turned off on a reachable database", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: true });

    await revokeAnonymousAccess();

    expect(await findConfirmation()).toBeInTheDocument();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should focus Cancel in the confirmation, so Enter does not revoke", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: true });

    await revokeAnonymousAccess();

    const cancel = within(await findConfirmation()).getByRole("button", {
      name: "Cancel",
    });
    await waitFor(() => expect(cancel).toHaveFocus());
  });

  it("should leave the switch on and send nothing when the confirmation is declined", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: true });

    await revokeAnonymousAccess();
    await userEvent.click(
      within(await findConfirmation()).getByRole("button", { name: "Cancel" }),
    );

    expect(queryConfirmation()).not.toBeInTheDocument();
    expect(screen.getByLabelText("Allow anonymous access")).toBeChecked();
    expect(await findRequests("PUT")).toHaveLength(0);
  });

  it("should revoke the grant and confirm it with a toast once the admin confirms", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: true });

    await revokeAnonymousAccess();
    await confirmRevoke();

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
    expect(
      await screen.findByText("Anonymous access disallowed"),
    ).toBeInTheDocument();
  });

  it("should not ask about a database nothing anonymous reaches", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: false });

    await revokeAnonymousAccess();

    expect(queryConfirmation()).not.toBeInTheDocument();
    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: false,
    });
  });

  it("should never ask when the grant is turned on, since that only widens what works", async () => {
    await setup({
      database: routedDatabase({ router_anonymous_access_granted: false }),
      anonymouslyReachable: true,
    });

    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );

    expect(queryConfirmation()).not.toBeInTheDocument();
    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    expect(puts[0].body).toEqual({
      user_attribute: "cool_guy",
      anonymous_access_granted: true,
    });
  });

  it("should say what stops working without over-claiming which surface reaches the database", async () => {
    await setup({ database: grantedDatabase(), anonymouslyReachable: true });

    await revokeAnonymousAccess();

    const confirmation = await findConfirmation();
    expect(confirmation).toHaveTextContent(
      "through a public link or a published guest embed",
    );
    expect(confirmation).toHaveTextContent("stop returning data");
    expect(confirmation).not.toHaveTextContent("not listed here");
  });

  it("should leave a just-stored router untouched when the confirmation is declined", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await pickUserAttribute("cool_guy");
    await revokeAnonymousAccess();
    await userEvent.click(
      within(await findConfirmation()).getByRole("button", { name: "Cancel" }),
    );

    expect(screen.getByLabelText("Enable database routing")).toBeChecked();
    const grant = screen.getByLabelText("Allow anonymous access");
    expect(grant).toBeChecked();
    expect(grant).toBeEnabled();
    expect(await findRequests("PUT")).toHaveLength(1);
  });

  it("should not ask again about an answer the admin is still free to revise", async () => {
    await setup({
      database: routingCapableDatabase({ router_user_attribute: null }),
      anonymouslyReachable: true,
    });

    await enableRoutingAndAnswer("Keep serving them");
    await userEvent.click(screen.getByLabelText("Allow anonymous access"));

    expect(queryConfirmation()).not.toBeInTheDocument();
    expect(screen.getByLabelText("Allow anonymous access")).not.toBeChecked();
    expect(await findRequests("PUT")).toHaveLength(0);
  });
});

describe("DatabaseRoutingSection anonymous reach list", () => {
  const KEEPS_WORKING = "These keep working while anonymous access is allowed:";
  const HAS_STOPPED = "These have stopped returning data:";
  const AT_STAKE = "Anonymous visitors reach this database through:";
  const WILL_STOP = "These will stop returning data:";
  const SETTINGS_LINK = "See public sharing settings";

  const findList = () => screen.findByTestId("anonymous-reach-list");
  const queryList = () => screen.queryByTestId("anonymous-reach-list");
  const rowsOf = (list: HTMLElement) => within(list).getAllByRole("listitem");

  const grantedDatabase = (overrides: Partial<Database> = {}) =>
    routedDatabase({ router_anonymous_access_granted: true, ...overrides });

  const openRevokeConfirmation = async () => {
    await userEvent.click(
      await screen.findByLabelText("Allow anonymous access"),
    );
    return screen.findByRole("dialog", {
      name: "Stop serving anonymous visitors?",
    });
  };

  describe("in the question raised at the toggle", () => {
    const setupUnansweredRouter = (reach: DatabaseAnonymousReach) =>
      setup({
        database: routingCapableDatabase({ router_user_attribute: null }),
        reach,
      });

    it("should name what the decision is about, before anything is sent", async () => {
      await setupUnansweredRouter(
        reachServing([
          reachingEntity({ id: 11, name: "Quarterly revenue" }),
          reachingEntity({ id: 12, model: "card", name: "Signups by week" }),
        ]),
      );

      await userEvent.click(screen.getByLabelText("Enable database routing"));

      const question = await findQuestion();
      expect(question).toHaveTextContent(AT_STAKE);
      const dashboardLink = within(question).getByRole("link", {
        name: "Quarterly revenue",
      });
      expect(dashboardLink).toHaveAttribute(
        "href",
        "/dashboard/11-quarterly-revenue",
      );
      expect(dashboardLink).toHaveAttribute("target", "_blank");
      expect(
        within(question).getByRole("link", { name: "Signups by week" }),
      ).toHaveAttribute("href", "/question/12-signups-by-week");
      expect(await findRequests("PUT")).toHaveLength(0);
    });

    it("should show at most five rows and count the rest", async () => {
      await setupUnansweredRouter(reachServing(reachingEntities(8)));

      await userEvent.click(screen.getByLabelText("Enable database routing"));

      const list = within(await findQuestion()).getByTestId(
        "anonymous-reach-list",
      );
      expect(rowsOf(list)).toHaveLength(5);
      expect(list).toHaveTextContent("3 more are not listed here.");
    });

    it("should count against the exact total even when the server cap hid the rest", async () => {
      await setupUnansweredRouter(reachServing(reachingEntities(100), 412));

      await userEvent.click(screen.getByLabelText("Enable database routing"));

      const list = within(await findQuestion()).getByTestId(
        "anonymous-reach-list",
      );
      expect(rowsOf(list)).toHaveLength(5);
      expect(list).toHaveTextContent("407 more are not listed here.");
    });

    it("should not send the admin out of a decision it has not taken yet", async () => {
      await setupUnansweredRouter(reachServing(reachingEntities(100), 412));

      await userEvent.click(screen.getByLabelText("Enable database routing"));

      expect(
        within(await findQuestion()).queryByRole("link", {
          name: SETTINGS_LINK,
        }),
      ).not.toBeInTheDocument();
    });
  });

  describe("in the revoke confirmation", () => {
    it("should carry the same five-row list", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing(reachingEntities(7)),
      });

      const confirmation = await openRevokeConfirmation();

      expect(confirmation).toHaveTextContent(WILL_STOP);
      const list = within(confirmation).getByTestId("anonymous-reach-list");
      expect(rowsOf(list)).toHaveLength(5);
      expect(list).toHaveTextContent("2 more are not listed here.");
    });

    it("should still revoke the grant with the list in front of the admin", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing([reachingEntity()]),
      });

      const confirmation = await openRevokeConfirmation();
      await userEvent.click(
        within(confirmation).getByRole("button", { name: "Stop serving them" }),
      );

      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].body).toEqual({
        user_attribute: "cool_guy",
        anonymous_access_granted: false,
      });
    });
  });

  describe("in the panel", () => {
    it("should carry the list in the stopped-serving warning", async () => {
      await setup({
        database: routedDatabase({ router_anonymous_access_granted: false }),
        reach: reachServing([reachingEntity()]),
      });

      const warning = await screen.findByRole("alert", {
        name: "This database has stopped serving anonymous visitors",
      });

      const list = within(warning).getByTestId("anonymous-reach-list");
      expect(list).toHaveTextContent(HAS_STOPPED);
      expect(
        within(list).getByRole("link", { name: "Quarterly revenue" }),
      ).toBeInTheDocument();
    });

    it("should say what the grant keeps working while it stands", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing([reachingEntity()]),
      });

      const list = await findList();
      expect(list).toHaveTextContent(KEEPS_WORKING);
      expect(list).not.toHaveTextContent(HAS_STOPPED);
      expect(within(list).getByRole("list")).toHaveAccessibleName(
        KEEPS_WORKING,
      );
      expect(
        screen.queryByRole("alert", {
          name: "This database has stopped serving anonymous visitors",
        }),
      ).not.toBeInTheDocument();
    });

    it("should show nothing while routing is off", async () => {
      await setup({
        database: routingCapableDatabase({ router_user_attribute: null }),
        reach: reachServing([reachingEntity()]),
      });

      // expands the panel without enabling routing
      await userEvent.click(screen.getByLabelText("chevrondown icon"));

      expect(queryList()).not.toBeInTheDocument();
    });

    it("should show the list while routing is only being turned on", async () => {
      await setup({
        database: routingCapableDatabase({ router_user_attribute: null }),
        reach: reachServing([reachingEntity()]),
      });

      await enableRoutingAndAnswer("Keep serving them");

      const list = await findList();
      expect(list).toHaveTextContent(KEEPS_WORKING);
    });

    it("should name what a chosen but unstored refusal will stop", async () => {
      await setup({
        database: routingCapableDatabase({ router_user_attribute: null }),
        reach: reachServing([reachingEntity()]),
      });

      await enableRoutingAndAnswer("Stop serving them");

      const list = await findList();
      expect(list).toHaveTextContent(WILL_STOP);
      expect(list).not.toHaveTextContent(HAS_STOPPED);
    });

    it("should leave the open question to carry the list on its own", async () => {
      await setup({
        database: routingCapableDatabase({ router_user_attribute: null }),
        reach: reachServing([reachingEntity()]),
      });

      await userEvent.click(screen.getByLabelText("Enable database routing"));

      const question = await findQuestion();
      expect(
        within(question).getByTestId("anonymous-reach-list"),
      ).toBeInTheDocument();
      expect(screen.getAllByTestId("anonymous-reach-list")).toHaveLength(1);
    });

    it("should list everything the server served, in a bounded scrolling region", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing(reachingEntities(100)),
      });

      const list = await findList();
      expect(rowsOf(list)).toHaveLength(100);
      expect(within(list).getByTestId("anonymous-reach-scroll")).toHaveStyle({
        maxHeight: "13.75rem",
      });
    });

    it("should say how many the cap left out and point at the public-sharing settings", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing(reachingEntities(3), 43),
      });

      const list = await findList();
      expect(list).toHaveTextContent("40 more are not listed here.");
      expect(
        within(list).getByRole("link", { name: SETTINGS_LINK }),
      ).toHaveAttribute("href", "/admin/settings/public-sharing");
    });

    it("should say nothing about unlisted rows when it is showing them all", async () => {
      await setup({
        database: grantedDatabase(),
        reach: reachServing(reachingEntities(3)),
      });

      const list = await findList();
      expect(list).not.toHaveTextContent("not listed here");
      expect(
        within(list).queryByRole("link", { name: SETTINGS_LINK }),
      ).not.toBeInTheDocument();
    });

    it("should render nothing when nothing anonymous reaches the database", async () => {
      await setup({ database: grantedDatabase(), anonymouslyReachable: false });

      expect(queryList()).not.toBeInTheDocument();
    });
  });

  describe("a row", () => {
    const setupRows = (data: AnonymouslyReachableEntity[]) =>
      setup({ database: grantedDatabase(), reach: reachServing(data) });

    it("should name the entity and link through to it", async () => {
      await setupRows([
        reachingEntity({
          id: 11,
          model: "dashboard",
          name: "Quarterly revenue",
        }),
        reachingEntity({ id: 12, model: "card", name: "Signups by week" }),
        reachingEntity({ id: 13, model: "document", name: "Launch notes" }),
        reachingEntity({ id: 14, model: "dataset", name: "Clean orders" }),
        reachingEntity({ id: 15, model: "metric", name: "Revenue" }),
      ]);

      const list = await findList();
      const hrefOf = (name: string) =>
        within(list).getByRole("link", { name }).getAttribute("href");
      expect(hrefOf("Quarterly revenue")).toBe(
        "/dashboard/11-quarterly-revenue",
      );
      expect(hrefOf("Signups by week")).toBe("/question/12-signups-by-week");
      expect(hrefOf("Launch notes")).toBe("/document/13-launch-notes");
      expect(hrefOf("Clean orders")).toBe("/model/14-clean-orders");
      expect(hrefOf("Revenue")).toBe("/metric/15-revenue");
    });

    it("should say which anonymous surfaces reach the database through it", async () => {
      await setupRows([
        reachingEntity({
          id: 11,
          name: "Only public",
          surfaces: ["public-link"],
        }),
        reachingEntity({
          id: 12,
          name: "Only embedded",
          surfaces: ["guest-embed"],
        }),
        reachingEntity({
          id: 13,
          name: "Both ways",
          surfaces: ["guest-embed", "public-link"],
        }),
      ]);

      const [publicOnly, embedOnly, bothWays] = rowsOf(await findList());
      expect(publicOnly).toHaveTextContent("Only public");
      expect(publicOnly).toHaveTextContent("Public link");
      expect(embedOnly).toHaveTextContent("Only embedded");
      expect(embedOnly).toHaveTextContent("Guest embed");
      expect(bothWays).toHaveTextContent("Both ways");
      expect(bothWays).toHaveTextContent("Public link and guest embed");
    });

    it("should say when its only path to the database is a filter's value list", async () => {
      await setupRows([
        reachingEntity({
          id: 11,
          name: "Filtered elsewhere",
          reaches_indirectly: true,
        }),
        reachingEntity({ id: 12, name: "Built on this database" }),
      ]);

      const indirectLine =
        "Reaches this database through a filter's value list";
      const [indirect, direct] = rowsOf(await findList());
      expect(indirect).toHaveTextContent("Filtered elsewhere");
      expect(indirect).toHaveTextContent(indirectLine);
      expect(direct).toHaveTextContent("Built on this database");
      expect(direct).not.toHaveTextContent(indirectLine);
    });

    it("should offer no action, destructive or otherwise", async () => {
      await setupRows(reachingEntities(3));

      const list = await findList();
      expect(within(list).queryAllByRole("button")).toHaveLength(0);
      expect(
        within(list).queryByText(/revoke|unpublish|disable/i),
      ).not.toBeInTheDocument();
    });
  });

  it("should render nothing at all for a non-admin", async () => {
    await setup({ database: grantedDatabase(), isAdmin: false });

    expect(
      await screen.findByLabelText("Allow anonymous access"),
    ).toBeDisabled();
    expect(queryList()).not.toBeInTheDocument();
  });
});

describe("DatabaseRoutingSection updates before the server answers", () => {
  it("should show a chosen user attribute before the server answers", async () => {
    const { releaseRouterUpdate } = await setup({
      database: routedDatabase(),
      holdRouterUpdate: true,
    });

    await pickUserAttribute("boss_gal");

    await waitFor(() =>
      expect(screen.getByTestId("db-routing-user-attribute")).toHaveValue(
        "boss_gal",
      ),
    );
    expect(
      screen.queryByText("Database routing updated"),
    ).not.toBeInTheDocument();

    releaseRouterUpdate();

    expect(
      await screen.findByText("Database routing updated"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("db-routing-user-attribute")).toHaveValue(
      "boss_gal",
    );
  });

  it("should show a changed anonymous access grant before the server answers", async () => {
    const { releaseRouterUpdate } = await setup({
      database: routedDatabase({ router_anonymous_access_granted: true }),
      holdRouterUpdate: true,
    });

    await userEvent.click(screen.getByLabelText("Allow anonymous access"));

    await waitFor(() =>
      expect(screen.getByLabelText("Allow anonymous access")).not.toBeChecked(),
    );
    expect(
      screen.queryByText("Anonymous access disallowed"),
    ).not.toBeInTheDocument();

    releaseRouterUpdate();

    expect(
      await screen.findByText("Anonymous access disallowed"),
    ).toBeInTheDocument();
    expect(screen.getByLabelText("Allow anonymous access")).not.toBeChecked();
  });
});

describe("DatabaseRoutingSection failure to switch stored routing off", () => {
  it("should show the error in a toast", async () => {
    await setup({ database: routedDatabase(), routerUpdateStatus: 400 });

    await userEvent.click(screen.getByLabelText("Enable database routing"));

    const toast = await screen.findByTestId("toast-undo");
    expect(within(toast).getByText(ROUTER_UPDATE_ERROR)).toBeInTheDocument();
    await waitFor(() =>
      expect(screen.getByLabelText("Enable database routing")).toBeChecked(),
    );
  });
});
