import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetOAuthClientEndpoint,
  setupGetOAuthClientNotFoundEndpoint,
  setupListOAuthClientsEndpoint,
  setupListOAuthClientsErrorEndpoint,
  setupOAuthAuthorizationsEndpoint,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { MonitorContent } from "metabase/monitor/components/MonitorLayout/MonitorContent";
import { PAGE_SIZE } from "metabase/monitor/constants";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type {
  OAuthClient,
  OAuthClientDetail,
  OAuthClientListResponse,
  UserListResult,
} from "metabase-types/api";
import {
  createMockListOAuthAuthorizationsResponse,
  createMockOAuthClient,
  createMockOAuthClientDetail,
  createMockUserListResult,
} from "metabase-types/api/mocks";

import { OAuthClientsPage } from "./OAuthClientsPage";

const PATHNAME = Urls.monitorOAuthClients();

type SetupOpts = {
  clients?: OAuthClient[];
  listOverrides?: Partial<OAuthClientListResponse>;
  listError?: boolean;
  details?: OAuthClientDetail[];
  detailNotFoundFor?: string;
  initialRoute?: string;
  users?: UserListResult[];
};

const FILTERABLE_USER = createMockUserListResult({
  id: 7,
  common_name: "Rasta Toucan",
});

const setup = ({
  clients = [createMockOAuthClient()],
  listOverrides = {},
  listError = false,
  details = [],
  detailNotFoundFor,
  initialRoute = PATHNAME,
  users = [FILTERABLE_USER],
}: SetupOpts = {}) => {
  if (listError) {
    setupListOAuthClientsErrorEndpoint();
  } else {
    setupListOAuthClientsEndpoint(clients, listOverrides);
  }

  details.forEach(setupGetOAuthClientEndpoint);
  if (detailNotFoundFor) {
    setupGetOAuthClientNotFoundEndpoint(detailNotFoundFor);
  }
  setupOAuthAuthorizationsEndpoint(
    createMockListOAuthAuthorizationsResponse({ data: [] }),
  );

  setupUsersEndpoints(users);

  const page = (
    <MonitorContent>
      <OAuthClientsPage />
    </MonitorContent>
  );

  return renderWithProviders(
    <Route path={PATHNAME}>
      <Route index element={page} />
      <Route path=":clientId" element={page} />
    </Route>,
    { withRouter: true, initialRoute },
  );
};

const LIST_PATH = "path:/api/ee/oauth-client-management";
const SEARCH_PLACEHOLDER = "Search by name, client ID or redirect URI…";
const PAGED = { total: PAGE_SIZE * 3, limit: PAGE_SIZE, offset: 0 };

const lastListCallUrl = () => {
  const calls = fetchMock.callHistory.calls(LIST_PATH);
  return calls[calls.length - 1]?.url ?? "";
};

const findLoadedTable = async () => {
  const table = await screen.findByTestId("oauth-clients-table");
  await waitFor(() => expect(table).toHaveAttribute("aria-busy", "false"));
  return table;
};

const getHeader = (name: string) =>
  screen.getByRole("columnheader", {
    name: new RegExp(`^${name}(?: \\w+ icon)?$`),
  });

const clickHeader = (name: string) => userEvent.click(getHeader(name));

const applyFilter = async (placeholder: string, option: string) => {
  await userEvent.click(screen.getByRole("button", { name: "Show filters" }));
  await userEvent.click(screen.getByPlaceholderText(placeholder));
  await userEvent.click(await screen.findByRole("option", { name: option }));
  await userEvent.click(screen.getByRole("button", { name: "Apply" }));
};

describe("OAuthClientsPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ height: 800, width: 1000 });
  });

  it.each([null, ""])(
    "names a client registered with %p as its name",
    async (client_name) => {
      setup({ clients: [createMockOAuthClient({ client_name })] });

      const table = await findLoadedTable();

      expect(within(table).getByText("Unnamed client")).toBeInTheDocument();
    },
  );

  it.each([
    { search: "", emptyLabel: "No active clients" },
    {
      search: "?tab=revoked",
      emptyLabel: "Clients you revoke will appear here.",
    },
  ])("shows the empty state for $search", async ({ search, emptyLabel }) => {
    setup({ clients: [], initialRoute: `${PATHNAME}${search}` });

    const table = await findLoadedTable();

    expect(within(table).getByText(emptyLabel)).toBeInTheDocument();
  });

  it("switches to the Revoked tab, keeping it in the URL", async () => {
    const { router } = setup();

    await findLoadedTable();
    await userEvent.click(screen.getByTestId("oauth-clients-tab-revoked"));

    await waitFor(() => expect(lastListCallUrl()).toContain("status=revoked"));
    await waitFor(() =>
      expect(router?.location.search).toContain("tab=revoked"),
    );
    expect(
      screen.getByText("Revoked clients are kept on record."),
    ).toBeInTheDocument();
  });

  it("pages through the clients, keeping the page in the URL and showing the total", async () => {
    const { router } = setup({ listOverrides: PAGED });

    await findLoadedTable();
    expect(screen.getByTestId("pagination-total")).toHaveTextContent(
      String(PAGED.total),
    );

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    await waitFor(() =>
      expect(lastListCallUrl()).toContain(`offset=${PAGE_SIZE}`),
    );
    expect(router?.location.search).toContain("page=1");
  });

  it.each([
    { search: "?page=2", status: "active", page: 2 },
    { search: "?tab=revoked&page=1", status: "revoked", page: 1 },
  ])(
    "asks for the page and status named by $search on mount",
    async ({ search, status, page }) => {
      setup({
        clients: [],
        initialRoute: `${PATHNAME}${search}`,
        listOverrides: { total: PAGE_SIZE * 5 },
      });

      await findLoadedTable();

      const url = lastListCallUrl();
      expect(url).toContain(`status=${status}`);
      expect(url).toContain(`limit=${PAGE_SIZE}`);
      expect(url).toContain(`offset=${page * PAGE_SIZE}`);
    },
  );

  it.each([
    { name: "only spaces", typed: "   ", sent: null },
    { name: "text between spaces", typed: "  ann  ", sent: "ann" },
  ])(
    "trims a search of $name, sending no search when nothing is left",
    async ({ typed, sent }) => {
      setup({ listOverrides: PAGED, initialRoute: `${PATHNAME}?page=2` });

      await findLoadedTable();
      await userEvent.type(
        screen.getByPlaceholderText(SEARCH_PLACEHOLDER),
        typed,
      );

      const lastListParams = () => new URL(lastListCallUrl()).searchParams;
      await waitFor(() => expect(lastListParams().get("offset")).toBe("0"));
      expect(lastListParams().get("query")).toBe(sent);
    },
  );

  it("searches by name, client ID or redirect URI from the first page", async () => {
    const { router } = setup({
      listOverrides: PAGED,
      initialRoute: `${PATHNAME}?page=2`,
    });

    await findLoadedTable();
    await userEvent.type(
      screen.getByPlaceholderText(SEARCH_PLACEHOLDER),
      "reporting bot",
    );

    await waitFor(() =>
      expect(lastListCallUrl()).toContain("query=reporting+bot"),
    );
    expect(lastListCallUrl()).toContain("offset=0");
    await waitFor(() =>
      expect(router?.location.search).toContain("query=reporting+bot"),
    );
  });

  it("filters by when a client registered and by who connected it, back on the first page", async () => {
    const { router } = setup({
      listOverrides: PAGED,
      initialRoute: `${PATHNAME}?page=2`,
    });

    await findLoadedTable();
    await userEvent.click(screen.getByRole("button", { name: "Show filters" }));
    await userEvent.click(screen.getByPlaceholderText("Any time"));
    await userEvent.click(
      await screen.findByRole("option", { name: "Past week" }),
    );
    await userEvent.click(screen.getByRole("combobox", { name: "User" }));
    await userEvent.click(
      await screen.findByRole("option", { name: "Rasta Toucan" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Apply" }));

    await waitFor(() => expect(lastListCallUrl()).toContain("user-id=7"));
    expect(lastListCallUrl()).toContain("registered-after=");
    expect(lastListCallUrl()).toContain("offset=0");
    await waitFor(() =>
      expect(router?.location.search).toContain("registered=week"),
    );
    expect(router?.location.search).toContain("user=7");
    expect(router?.location.search).not.toContain("page=2");
  });

  it("filters by when a client was last used, back on the first page", async () => {
    const { router } = setup({
      listOverrides: PAGED,
      initialRoute: `${PATHNAME}?page=2`,
    });

    await findLoadedTable();
    await applyFilter("Any time, used or not", "Past hour");

    await waitFor(() =>
      expect(lastListCallUrl()).toContain("last-used-after="),
    );
    expect(lastListCallUrl()).toContain("offset=0");
    await waitFor(() =>
      expect(router?.location.search).toContain("last_used=hour"),
    );
    expect(router?.location.search).not.toContain("page=2");
  });

  it("clears the filters, back on the first page", async () => {
    const { router } = setup({
      listOverrides: PAGED,
      initialRoute: `${PATHNAME}?page=2&registered=week&user=7`,
    });

    await findLoadedTable();
    await userEvent.click(screen.getByRole("button", { name: "Show filters" }));
    await userEvent.click(
      screen.getByRole("button", { name: "Clear filters" }),
    );

    await waitFor(() =>
      expect(lastListCallUrl()).not.toContain("registered-after="),
    );
    expect(lastListCallUrl()).not.toContain("user-id=");
    expect(lastListCallUrl()).toContain("offset=0");
    await waitFor(() =>
      expect(router?.location.search).not.toContain("registered=week"),
    );
    expect(router?.location.search).not.toContain("user=7");
    expect(router?.location.search).not.toContain("page=2");
  });

  it.each([
    { search: "", header: "Client", column: "client_name", direction: "asc" },
    {
      search: "",
      header: "Last used",
      column: "last_used_at",
      direction: "desc",
    },
    {
      search: "?tab=revoked",
      header: "Revoked",
      column: "revoked_at",
      direction: "desc",
    },
  ])(
    "sorts on $header, $direction first",
    async ({ search, header, column, direction }) => {
      setup({ initialRoute: `${PATHNAME}${search}` });

      await findLoadedTable();
      await clickHeader(header);

      await waitFor(() =>
        expect(lastListCallUrl()).toContain(`sort-column=${column}`),
      );
      expect(lastListCallUrl()).toContain(`sort-direction=${direction}`);
    },
  );

  it("sorts on a count header largest first, then smallest, from the first page and keeping the sort in the URL", async () => {
    const { router } = setup({
      listOverrides: PAGED,
      initialRoute: `${PATHNAME}?page=2`,
    });

    await findLoadedTable();
    await clickHeader("Users");

    await waitFor(() =>
      expect(lastListCallUrl()).toContain("sort-column=user_count"),
    );
    expect(lastListCallUrl()).toContain("sort-direction=desc");
    expect(lastListCallUrl()).toContain("offset=0");
    await waitFor(() =>
      expect(router?.location.search).toContain("sort_column=user_count"),
    );
    expect(router?.location.search).not.toContain("page=2");

    await clickHeader("Users");

    await waitFor(() =>
      expect(lastListCallUrl()).toContain("sort-direction=asc"),
    );
  });

  it("offers no sort on the columns the endpoint cannot order by", async () => {
    setup();

    await findLoadedTable();

    expect(getHeader("Redirect URIs")).not.toHaveAttribute("tabindex");
    expect(getHeader("Registered")).toHaveAttribute("tabindex", "0");
  });

  it("shows an error when the clients cannot be loaded", async () => {
    setup({ listError: true });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByText("No active clients")).not.toBeInTheDocument();
  });

  describe("the client detail sidebar", () => {
    const CLIENT_ID = "client-abc";

    const sidebar = () => screen.getByTestId("oauth-client-detail-sidebar");

    const openSidebar = async () => {
      await findLoadedTable();
      await userEvent.click(
        screen.getByTestId(`oauth-client-row-${CLIENT_ID}`),
      );
      await screen.findByTestId("oauth-client-detail-sidebar");
      await within(sidebar()).findByText("mb:full");
    };

    it("opens on the clicked client at its own URL, keeping the list's URL state", async () => {
      const { router } = setup({
        clients: [
          createMockOAuthClient({
            client_id: CLIENT_ID,
            client_name: "Claude Code",
          }),
        ],
        details: [
          createMockOAuthClientDetail({
            client_id: CLIENT_ID,
            client_name: "Claude Code",
          }),
        ],
        listOverrides: { total: PAGE_SIZE * 2 },
        initialRoute: `${PATHNAME}?page=1`,
      });

      await openSidebar();

      expect(within(sidebar()).getByText("Claude Code")).toBeInTheDocument();
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`${PATHNAME}/${CLIENT_ID}`),
      );
      expect(router?.location.search).toContain("page=1");
    });

    it("steps through the clients on the page with previous and next", async () => {
      const { router } = setup({
        clients: [
          createMockOAuthClient({ client_id: "client-1" }),
          createMockOAuthClient({ client_id: CLIENT_ID }),
          createMockOAuthClient({ client_id: "client-3" }),
        ],
        details: [
          createMockOAuthClientDetail({ client_id: "client-1" }),
          createMockOAuthClientDetail({ client_id: CLIENT_ID }),
          createMockOAuthClientDetail({ client_id: "client-3" }),
        ],
      });

      await openSidebar();

      await userEvent.click(
        within(sidebar()).getByRole("button", { name: "Next client" }),
      );
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`${PATHNAME}/client-3`),
      );

      await userEvent.click(
        within(sidebar()).getByRole("button", { name: "Previous client" }),
      );
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`${PATHNAME}/${CLIENT_ID}`),
      );
    });

    it("requests a client id that holds a path as one path segment", async () => {
      const clientId = "../../user";
      setup({
        details: [
          createMockOAuthClientDetail({
            client_id: clientId,
            client_name: "Path Bot",
          }),
        ],
        initialRoute: Urls.monitorOAuthClientDetail(clientId),
      });

      expect(await screen.findByText("Path Bot")).toBeInTheDocument();
      expect(
        fetchMock.callHistory.called(
          "path:/api/ee/oauth-client-management/..%2F..%2Fuser",
        ),
      ).toBe(true);
    });

    it("closes back to the list with the page and tab intact", async () => {
      const { router } = setup({
        clients: [createMockOAuthClient({ client_id: CLIENT_ID })],
        details: [createMockOAuthClientDetail({ client_id: CLIENT_ID })],
        listOverrides: { total: PAGE_SIZE * 2 },
        initialRoute: `${PATHNAME}?page=1`,
      });

      await openSidebar();
      await userEvent.click(
        within(sidebar()).getByRole("button", { name: "Close" }),
      );

      await waitFor(() => expect(router?.location.pathname).toBe(PATHNAME));
      expect(router?.location.search).toContain("page=1");
      expect(
        screen.queryByTestId("oauth-client-detail-sidebar"),
      ).not.toBeInTheDocument();
    });

    it("says a client is no longer registered even while the list still has its row, because the server has contradicted it", async () => {
      setup({
        clients: [
          createMockOAuthClient({
            client_id: CLIENT_ID,
            client_name: "Claude Code",
          }),
        ],
        detailNotFoundFor: CLIENT_ID,
        initialRoute: `${PATHNAME}/${CLIENT_ID}`,
      });

      await screen.findByTestId("oauth-client-detail-sidebar");

      expect(
        await within(sidebar()).findByText(
          "This client is no longer registered.",
        ),
      ).toBeInTheDocument();
      expect(
        within(sidebar()).queryByTestId("oauth-client-details"),
      ).not.toBeInTheDocument();
      expect(
        within(sidebar()).queryByTestId("oauth-client-users"),
      ).not.toBeInTheDocument();
    });
  });
});
