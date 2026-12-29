import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupSearchEndpoints,
  setupSearchErrorEndpoint,
} from "__support__/server-mocks";
import { act, screen, waitFor, within } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import * as SearchAnalytics from "metabase/common/search/analytics";
import {
  createMockCollection,
  createMockDatabase,
  createMockRecentModel,
  createMockRecentTableItem,
  createMockSearchResult,
  createMockSearchResults,
} from "metabase-types/api/mocks";

import { type CommonSetupProps, commonSetup } from "./setup";

// The search debounce is idle time in all but one test here, which asserts that
// the remote search waits for it.
let searchDebounceDuration = 0;

jest.mock("metabase/utils/constants", () => ({
  ...jest.requireActual("metabase/utils/constants"),
  get SEARCH_DEBOUNCE_DURATION() {
    return searchDebounceDuration;
  },
}));

const withRealSearchDebounce = () => {
  const actual = jest.requireActual("metabase/utils/constants");
  beforeEach(() => {
    searchDebounceDuration = actual.SEARCH_DEBOUNCE_DURATION;
  });
  afterEach(() => {
    searchDebounceDuration = 0;
  });
};

const ACTIONS_DATABASE = createMockDatabase({
  settings: { "database-enable-actions": true },
});

const setup = (props: CommonSetupProps = {}) =>
  commonSetup({ ...props, isEE: false });

// The search section always shows one of these once the request is done.
const waitForSearchToSettle = () =>
  screen.findByText(/View and filter|No results for|Could not load/);

describe("PaletteResults", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("links a short displayed page to the request used by the clicked row", async () => {
    const track = jest.spyOn(Analytics, "trackSimpleEvent");
    const click = jest.spyOn(SearchAnalytics, "trackSearchClick");
    setup({ query: "ques" });
    const row = await screen.findByRole("option", { name: "Bar Question" });
    await userEvent.click(row);
    expect(click).toHaveBeenCalledTimes(1);
    const requestId = click.mock.calls[0][0].requestId;
    expect(requestId).toEqual(expect.any(String));
    expect(
      track.mock.calls.filter(([e]) => e.event === "palette_results_displayed"),
    ).toEqual([
      [
        {
          event: "palette_results_displayed",
          event_detail: requestId,
          duration_ms: expect.any(Number),
          result: "2",
        },
      ],
    ]);
  });

  it("counts an empty page without counting the placeholder", async () => {
    const track = jest.spyOn(Analytics, "trackSimpleEvent");
    setup({ query: "zzzz", searchItems: [] });
    await screen.findByText(/No results for/);
    expect(track).toHaveBeenCalledWith(
      expect.objectContaining({
        event: "palette_results_displayed",
        result: "0",
      }),
    );
  });

  it("does not count a superseded search as displayed", async () => {
    const track = jest.spyOn(Analytics, "trackSimpleEvent");
    setup({ query: "ques" });
    setupSearchEndpoints([createMockSearchResult({ name: "Question" })], 300);
    await waitFor(() =>
      expect(
        fetchMock.callHistory
          .calls("path:/api/search")
          .some(({ url }) => new URL(url).searchParams.get("q") === "ques"),
      ).toBe(true),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Search for dashboard" }),
    );
    await screen.findByText(/No results for “dashboard”/);
    expect(
      track.mock.calls.filter(([e]) => e.event === "palette_results_displayed"),
    ).toEqual([[expect.objectContaining({ result: "0" })]]);
  });

  it("does not count a background refetch as another display", async () => {
    const track = jest.spyOn(Analytics, "trackSimpleEvent");
    setup({ query: "ques" });
    await screen.findByRole("option", { name: "Bar Question" });
    const searches = () =>
      fetchMock.callHistory
        .calls("path:/api/search")
        .filter(({ url }) => new URL(url).searchParams.get("q") === "ques");
    expect(searches()).toHaveLength(1);

    setupSearchEndpoints([
      createMockSearchResult({ id: 9, name: "New ques", model: "card" }),
    ]);
    await userEvent.click(
      screen.getByRole("button", { name: "Invalidate search results" }),
    );
    await screen.findByRole("option", { name: "New ques" });
    expect(searches()).toHaveLength(2);
    expect(
      track.mock.calls.filter(([e]) => e.event === "palette_results_displayed"),
    ).toHaveLength(1);
  });

  it("should not show actions when there is no search query", async () => {
    setup();
    expect(await screen.findByText("Recents")).toBeInTheDocument();
    expect(screen.queryByText("New question")).not.toBeInTheDocument();
    expect(screen.queryByText("New SQL query")).not.toBeInTheDocument();
    expect(screen.queryByText("New dashboard")).not.toBeInTheDocument();

    expect(screen.queryByText("Results")).not.toBeInTheDocument();
  });

  it("should show actions when there is a search query", async () => {
    setup({ query: "new" });
    expect(await screen.findByText("New question")).toBeInTheDocument();
    expect(await screen.findByText("New dashboard")).toBeInTheDocument();
    expect(await screen.findByText("New collection")).toBeInTheDocument();

    expect(await screen.findByText("Results")).toBeInTheDocument();
  });

  describe("with the real search debounce", () => {
    withRealSearchDebounce();

    it("includes the debounce in time to display results", async () => {
      const track = jest.spyOn(Analytics, "trackSimpleEvent");
      setup({ query: "ques" });
      await screen.findByRole("option", { name: "Bar Question" });
      const display = track.mock.calls.find(
        ([e]) => e.event === "palette_results_displayed",
      );
      // Allow for timer rounding around the start of the effect.
      expect(display?.[0].duration_ms).toBeGreaterThanOrEqual(
        searchDebounceDuration - 10,
      );
    });

    it("reports one display when the user undoes an edit before it settles", async () => {
      const track = jest.spyOn(Analytics, "trackSimpleEvent");
      setup({ query: "ques" });
      await screen.findByRole("option", { name: "Bar Question" });
      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Search for ques" }),
      );
      await screen.findByRole("option", { name: "Bar Question" });

      setupSearchEndpoints([
        createMockSearchResult({ id: 9, name: "New ques", model: "card" }),
      ]);
      await userEvent.click(
        screen.getByRole("button", { name: "Invalidate search results" }),
      );
      await screen.findByRole("option", { name: "New ques" });

      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Search for ques" }),
      );
      await screen.findByRole("option", { name: "New ques" });
      expect(
        track.mock.calls.filter(
          ([e]) => e.event === "palette_results_displayed",
        ),
      ).toHaveLength(1);
    });

    it("reports a response that arrives during an edit the user undoes", async () => {
      const track = jest.spyOn(Analytics, "trackSimpleEvent");
      setup({ query: "ques" });
      const response = Promise.withResolvers<void>();
      fetchMock.removeRoute("search");
      fetchMock.get(
        "path:/api/search",
        async () => {
          await response.promise;
          return createMockSearchResults({
            items: [createMockSearchResult({ name: "Slow ques" })],
          });
        },
        { name: "search" },
      );
      await waitFor(() =>
        expect(
          fetchMock.callHistory
            .calls("path:/api/search")
            .some(({ url }) => new URL(url).searchParams.get("q") === "ques"),
        ).toBe(true),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      await act(async () => {
        response.resolve();
        await fetchMock.callHistory.flush(true);
      });
      await userEvent.click(
        screen.getByRole("button", { name: "Search for ques" }),
      );
      await screen.findByRole("option", { name: "Slow ques" });
      expect(
        track.mock.calls
          .map(([e]) => e)
          .filter((e) => e.event === "palette_results_displayed"),
      ).toEqual([expect.objectContaining({ result: "1" })]);
    });

    it("hides the link to the earlier results when repeating a search fails", async () => {
      setup({ query: "ques" });
      expect(await screen.findByText(/View and filter/)).toBeInTheDocument();
      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      await screen.findByRole("option", { name: "Bar Dashboard" });
      setupSearchErrorEndpoint({ status: 503, message: "Unavailable" });
      await userEvent.click(
        screen.getByRole("button", { name: "Search for ques" }),
      );
      expect(await screen.findByText("Unavailable")).toBeInTheDocument();
      expect(screen.queryByText(/View and filter/)).not.toBeInTheDocument();
    });

    it("hides the link to the previous results while the new text settles", async () => {
      setup({ query: "ques" });
      expect(await screen.findByText(/View and filter/)).toBeInTheDocument();
      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      expect(await screen.findByText("Loading...")).toBeInTheDocument();
      expect(screen.queryByText(/View and filter/)).not.toBeInTheDocument();
      expect(await screen.findByText(/View and filter/)).toBeInTheDocument();
    });

    it("reports each request once when the user returns to an earlier search", async () => {
      const track = jest.spyOn(Analytics, "trackSimpleEvent");
      setup({ query: "ques" });
      await screen.findByRole("option", { name: "Bar Question" });
      await userEvent.click(
        screen.getByRole("button", { name: "Search for dashboard" }),
      );
      await screen.findByRole("option", { name: "Bar Dashboard" });

      setupSearchEndpoints([
        createMockSearchResult({ id: 9, name: "New ques", model: "card" }),
      ]);
      await userEvent.click(
        screen.getByRole("button", { name: "Search for ques" }),
      );
      await screen.findByRole("option", { name: "New ques" });

      const displayed = track.mock.calls
        .map(([e]) => e)
        .filter((e) => e.event === "palette_results_displayed");
      expect(displayed.map((e) => e.result)).toEqual(["2", "1", "1"]);
      expect(new Set(displayed.map((e) => e.event_detail)).size).toBe(3);
    });

    it("should surface static actions before the remote search debounce fires", async () => {
      setup({ query: "new" });

      expect(await screen.findByText("New question")).toBeInTheDocument();

      // useCommandPaletteBasicActions makes one baseline /api/search call; any
      // additional call means the debounced remote search has already run.
      expect(fetchMock.callHistory.calls("path:/api/search").length).toBe(1);
    });
  });

  //For some reason, New Question isn't showing up without searching. My guess is virtualization weirdness
  it("should allow you to create a new question", async () => {
    setup({ query: "ques" });
    expect(await screen.findByText("New question")).toBeInTheDocument();
  });

  it("should show you recent items", async () => {
    setup();
    expect(await screen.findByText("Recents")).toBeInTheDocument();
    expect(
      await screen.findByRole("option", { name: "Bar Dashboard" }),
    ).toHaveTextContent("lame collection");

    expect(
      await screen.findByRole("link", { name: "Bar Dashboard" }),
    ).toHaveAttribute("href", "/dashboard/1-bar-dashboard");

    expect(
      await screen.findByRole("option", { name: "Foo Question" }),
    ).toHaveTextContent("Our analytics");

    //Foo Question should be not be displayed with a verified badge in OSS
    expect(
      within(
        await screen.findByRole("option", { name: "Foo Question" }),
      ).queryByRole("img", { name: /verified_filled/ }),
    ).not.toBeInTheDocument();
  });

  it("should show recent items with the same name", async () => {
    setup({
      recents: [
        createMockRecentModel({
          name: "My Awesome Data",
        }),
        createMockRecentTableItem({
          model: "table",
          display_name: "My Awesome Data",
        }),
      ],
    });

    expect(await screen.findByText("Recents")).toBeInTheDocument();

    expect(
      await screen.findAllByRole("option", { name: "My Awesome Data" }),
    ).toHaveLength(2);
  });

  it("should allow you to search entities", async () => {
    setup({ query: "Bar" });

    await waitFor(() => {
      expect(screen.getByText("Results")).toBeInTheDocument();
    });

    expect(
      await screen.findByRole("option", { name: /View and filter/i }),
    ).toBeInTheDocument();

    expect(
      await screen.findByRole("option", { name: "Bar Dashboard" }),
    ).toBeInTheDocument();

    expect(
      await screen.findByRole("link", { name: "Bar Dashboard" }),
    ).toHaveAttribute("href", "/dashboard/1-bar-dashboard");

    expect(
      await screen.findByRole("option", { name: "Bar Dashboard" }),
    ).toHaveTextContent("Such Bar. Much Wow.");
  });

  it("should link a metric search result to its metric page", async () => {
    setup({
      query: "Count of orders",
      searchItems: [
        createMockSearchResult({
          id: 1,
          model: "card",
          name: "Count of orders by month",
        }),
        createMockSearchResult({
          id: 2,
          model: "metric",
          name: "Count of orders",
        }),
      ],
    });

    const option = await screen.findByRole("option", {
      name: "Count of orders",
    });
    expect(
      within(option).getByRole("link", { name: "Count of orders" }),
    ).toHaveAttribute("href", "/metric/2-count-of-orders");
  });

  it("should link a data app search result to its app", async () => {
    setup({
      query: "Link",
      searchItems: [
        createMockSearchResult({
          id: 7,
          model: "data-app",
          name: "Link Test",
          data_app_slug: "link-test",
        }),
      ],
    });

    expect(
      await screen.findByRole("link", { name: "Link Test" }),
    ).toHaveAttribute("href", "/apps/link-test");
  });

  it("should link an indexed record search result to the record in its model", async () => {
    setup({
      query: "marble shoes",
      searchItems: [
        createMockSearchResult({
          id: 1,
          model: "indexed-entity",
          name: "Rustic Paper Wallet",
          model_id: 3,
          model_name: "Products Model",
        }),
        createMockSearchResult({
          id: 2,
          model: "indexed-entity",
          name: "Small Marble Shoes",
          model_id: 3,
          model_name: "Products Model",
        }),
      ],
    });

    expect(
      await screen.findByRole("link", { name: "Small Marble Shoes" }),
    ).toHaveAttribute("href", "/model/3-products-model/2");
  });

  it("should label a data app search result as a data app, not by a collection", async () => {
    setup({
      query: "Link",
      searchItems: [
        createMockSearchResult({
          id: 7,
          model: "data-app",
          name: "Link Test",
          collection: createMockCollection({ name: "Shorebirds" }),
          data_app_slug: "link-test",
        }),
      ],
    });

    const option = await screen.findByRole("option", { name: "Link Test" });
    expect(option).toHaveTextContent("Data app");
    expect(option).not.toHaveTextContent("Shorebirds");
  });

  it("should label a dashboard question search result with its dashboard, not its collection", async () => {
    setup({
      query: "Total",
      searchItems: [
        createMockSearchResult({
          id: 8,
          model: "card",
          name: "Total Orders Dashboard Question",
          collection: createMockCollection({ name: "Shorebirds" }),
          dashboard: {
            id: 5,
            name: "Orders in a dashboard",
            moderation_status: null,
          },
        }),
      ],
    });

    const option = await screen.findByRole("option", {
      name: "Total Orders Dashboard Question",
    });
    expect(option).toHaveTextContent("Orders in a dashboard");
    expect(option).not.toHaveTextContent("Shorebirds");

    const paletteSearchRequests = fetchMock.callHistory
      .calls("path:/api/search")
      .map((call) => new URL(call.url).searchParams)
      .filter((params) => params.get("q") === "Total");
    expect(paletteSearchRequests.length).toBeGreaterThan(0);
    paletteSearchRequests.forEach((params) =>
      expect(params.get("include_dashboard_questions")).toBe("true"),
    );
  });

  it("should display collections that search results are from", async () => {
    setup({
      query: "ques",
    });
    expect(
      await screen.findByRole("option", { name: "Foo Question" }),
    ).toHaveTextContent("Our analytics");

    //Foo Question should not be displayed with a verified badge in OSS
    expect(
      within(
        await screen.findByRole("option", { name: "Foo Question" }),
      ).queryByRole("img", { name: /verified_filled/ }),
    ).not.toBeInTheDocument();

    expect(
      await screen.findByRole("option", { name: "Bar Question" }),
    ).toHaveTextContent("lame collection");

    // One call is always made to determine if the instance has models inside useCommandPaletteBasicActions
    expect(fetchMock.callHistory.calls("path:/api/search").length).toBe(2);
  });

  it("should provide links to settings pages for admins", async () => {
    setup({ query: "emai", isAdmin: true });
    expect(await screen.findByText("Admin")).toBeInTheDocument();
    expect(await screen.findByText("Settings - Email")).toBeInTheDocument();
  });

  it("should provide a link to Domains settings for admins", async () => {
    setup({ query: "doma", isAdmin: true });
    expect(await screen.findByText("Settings - Domains")).toBeInTheDocument();
  });

  it("should not provide links to settings pages for non-admins", async () => {
    setup({ query: "setu", isAdmin: false });
    await waitForSearchToSettle();
    expect(screen.queryByText("Admin")).not.toBeInTheDocument();
    expect(screen.queryByText("Settings - Setup")).not.toBeInTheDocument();
  });

  it("should not show a documentation search section", async () => {
    setup({ query: "kittens" });
    await waitForSearchToSettle();
    expect(
      screen.queryByText("Metabase documentation"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText(/Search Metabase's docs/),
    ).not.toBeInTheDocument();
  });

  it("should provide a link to the instance's API documentation", async () => {
    setup({ query: "api" });
    const link = await screen.findByRole("link", { name: "API documentation" });
    expect(link).toHaveAttribute("href", "http://localhost/api/docs/");
    expect(link).toHaveAttribute("target", "_blank");
  });

  it("should not show the API documentation link when there is no search query", async () => {
    setup();
    expect(await screen.findByText("Recents")).toBeInTheDocument();
    expect(screen.queryByText("API documentation")).not.toBeInTheDocument();
  });

  it("should provide a link to MCP settings for admins", async () => {
    setup({ query: "mcp", isAdmin: true });
    expect(
      await screen.findByRole("link", { name: "AI - MCP" }),
    ).toHaveAttribute("href", "/admin/metabot/mcp");
  });

  it("should not provide a link to MCP settings when AI features are off", async () => {
    setup({
      query: "mcp",
      isAdmin: true,
      settings: { "ai-features-enabled?": false },
    });
    await waitForSearchToSettle();
    expect(screen.queryByText("AI - MCP")).not.toBeInTheDocument();
  });

  it("should not provide a link to MCP settings for non-admins", async () => {
    setup({ query: "mcp", isAdmin: false });
    await waitForSearchToSettle();
    expect(screen.queryByText("AI - MCP")).not.toBeInTheDocument();
  });

  it("should provide links to admin pages for admins", async () => {
    setup({ query: "permi", isAdmin: true });
    expect(await screen.findByText("Admin")).toBeInTheDocument();
    expect(await screen.findByText("Permissions")).toBeInTheDocument();
  });

  it("should not provide links to admin pages for non-admins", async () => {
    setup({ query: "permi", isAdmin: false });
    await waitForSearchToSettle();
    expect(screen.queryByText("Admin")).not.toBeInTheDocument();
    expect(screen.queryByText("Permissions")).not.toBeInTheDocument();
  });

  it("should not compute search results if 'search-typeahead-enabled' is disabled", async () => {
    setup({ query: "ques", settings: { "search-typeahead-enabled": false } });
    expect(
      await screen.findByRole("option", { name: /View search results/ }),
    ).toBeInTheDocument();

    // One call is always made to determine if the instance has models inside useCommandPaletteBasicActions
    expect(fetchMock.callHistory.calls("path:/api/search").length).toBe(1);
  });

  it("should offer the Download diagnostics action", async () => {
    setup({ query: "issue" });
    expect(await screen.findByText("Download diagnostics")).toBeInTheDocument();
  });

  it("should offer the New embed action to admins", async () => {
    setup({ query: "new embed", isAdmin: true });
    expect(await screen.findByText("New embed")).toBeInTheDocument();
  });

  it("should not offer the New embed action to non-admins", async () => {
    setup({ query: "new embed", isAdmin: false });
    await waitForSearchToSettle();
    expect(screen.queryByText("New embed")).not.toBeInTheDocument();
  });

  it("should offer the New action action to admins", async () => {
    setup({
      query: "new action",
      isAdmin: true,
      databases: [ACTIONS_DATABASE],
    });
    expect(await screen.findByText("New action")).toBeInTheDocument();
  });

  it("should offer the New action action once a failed model check succeeds on reopening the palette", async () => {
    setup({
      query: "new action",
      isAdmin: true,
      databases: [ACTIONS_DATABASE],
    });
    setupSearchErrorEndpoint({ status: 503 });
    await waitForSearchToSettle();
    expect(screen.queryByText("New action")).not.toBeInTheDocument();

    setupSearchEndpoints([createMockSearchResult({ model: "dataset" })]);
    await userEvent.click(screen.getByRole("button", { name: "Hide palette" }));
    await userEvent.click(screen.getByRole("button", { name: "Show palette" }));

    expect(await screen.findByText("New action")).toBeInTheDocument();
  });

  it("should not offer the New action action to non-admins", async () => {
    setup({
      query: "new action",
      isAdmin: false,
      databases: [ACTIONS_DATABASE],
    });
    await waitForSearchToSettle();
    expect(screen.queryByText("New action")).not.toBeInTheDocument();
  });

  it("should start a new research", async () => {
    const { router } = setup({ query: "new research" });

    await userEvent.click(await screen.findByText("New research"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/question/research"),
    );
  });

  it("should not offer the New research action without NLQ access", async () => {
    setup({
      query: "new research",
      metabotPermissions: { "metabot-nlq": "no" },
    });

    await waitForSearchToSettle();
    await act(() => fetchMock.callHistory.flush(true));
    expect(screen.queryByText("New research")).not.toBeInTheDocument();
  });

  it("should start a new metric", async () => {
    const trackSimpleEvent = jest.spyOn(Analytics, "trackSimpleEvent");
    const { router } = setup({ query: "new met" });

    await userEvent.click(await screen.findByText("New metric"));

    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "metric_create_started",
      triggered_from: "command_palette",
    });
    await waitFor(() => expect(router?.location.pathname).toBe("/metric/new"));
  });

  it("should start a new document", async () => {
    const { router } = setup({ query: "new document" });

    await userEvent.click(await screen.findByText("New document"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/document/new"),
    );
    expect(router?.location.search).toBe("");
  });

  it("should start a new document in the current collection", async () => {
    const { router } = setup({
      query: "new document",
      collections: [createMockCollection({ id: 5, can_write: true })],
      initialRoute: "/collection/5-marketing",
      routePath: "/collection/:slug",
    });

    await userEvent.click(await screen.findByText("New document"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/document/new"),
    );
    expect(router?.location.search).toBe("?collectionId=5");
  });

  it("should not start a new document in a collection the user cannot write to", async () => {
    const { router } = setup({
      query: "new document",
      collections: [createMockCollection({ id: 5, can_write: false })],
      initialRoute: "/collection/5-marketing",
      routePath: "/collection/:slug",
    });

    await userEvent.click(await screen.findByText("New document"));

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/document/new"),
    );
    expect(router?.location.search).toBe("");
  });

  it("should not report a keyboard shortcut when an action is clicked", async () => {
    const trackSimpleEvent = jest.spyOn(Analytics, "trackSimpleEvent");
    setup({ query: "new met" });

    await userEvent.click(await screen.findByText("New metric"));

    expect(trackSimpleEvent).not.toHaveBeenCalledWith(
      expect.objectContaining({ event: "keyboard_shortcut_performed" }),
    );
  });

  it("should prompt admins to search everything when nothing matched", async () => {
    setup({
      query: "zzzz",
      isAdmin: true,
      settings: { "active-users-count": 2 },
    });

    expect(await screen.findByText("Search everything")).toBeInTheDocument();
  });

  it("should not prompt non-admins to search everything", async () => {
    setup({ query: "zzzz", settings: { "active-users-count": 2 } });

    await waitForSearchToSettle();
    expect(screen.queryByText("Search everything")).not.toBeInTheDocument();
  });

  it("should show why search failed", async () => {
    const track = jest.spyOn(Analytics, "trackSimpleEvent");
    setup({ query: "model" });
    setupSearchErrorEndpoint({
      status: 503,
      message: "Search is unavailable in this worktree.",
    });

    expect(
      await screen.findByText("Search is unavailable in this worktree."),
    ).toBeInTheDocument();
    expect(track).not.toHaveBeenCalledWith(
      expect.objectContaining({ event: "palette_results_displayed" }),
    );
  });

  it("should not allow you to select or click disabled items", async () => {
    setup({ query: "new question" });
    expect(await screen.findByLabelText(/No results/)).toHaveAttribute(
      "aria-disabled",
      "true",
    );
    expect(await screen.findByLabelText("New question")).toHaveAttribute(
      "aria-disabled",
      "false",
    );
  });
});
