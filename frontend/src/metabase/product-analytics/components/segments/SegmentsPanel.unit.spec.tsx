import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupSegmentStoreEndpoints } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Urls from "metabase/urls";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";
import * as Lib from "metabase-lib";
import type {
  CreateSegmentRequest,
  FieldValue,
  Segment,
  TestFilterSpec,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockSegment,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createOrdersTable,
} from "metabase-types/api/mocks/presets";

import type { SegmentItem } from "../../segments";
import {
  DISCOUNTED_ORDERS_SEGMENT,
  EVENT_NAMES_PROVIDER,
  PRICE_ABOVE_10,
  PRODUCTS_EVENT_TABLE,
  SEGMENTS_PROVIDER,
  createEventNameFilter,
  createEventNames,
  getFilterNames,
  getTableQuery,
} from "../../test-utils";

import { SegmentsPanel } from "./SegmentsPanel";

const BIG_ORDERS_SEGMENT = createMockSegment({
  id: 2,
  table_id: ORDERS_ID,
  name: "Big orders",
  description: "",
});

const createSegments = (count: number): Segment[] =>
  Array.from({ length: count }, (_, index) =>
    createMockSegment({
      id: index + 10,
      table_id: ORDERS_ID,
      name: `Segment ${index + 1}`,
    }),
  );

type SetupOpts = {
  segments?: Segment[];
  isAdmin?: boolean;
  isTablePublished?: boolean;
  storedSegments?: Segment[];
};

const setup = ({
  segments = [DISCOUNTED_ORDERS_SEGMENT, BIG_ORDERS_SEGMENT],
  isAdmin = false,
  isTablePublished = false,
  storedSegments = segments,
}: SetupOpts = {}) => {
  const { requests } = setupSegmentStoreEndpoints(storedSegments);
  const onFilter = jest.fn<void, [SegmentItem]>();
  const onClose = jest.fn<void, []>();
  const table = createOrdersTable({
    segments,
    collection: isTablePublished ? createMockCollection() : undefined,
  });

  renderWithProviders(
    <SegmentsPanel
      table={table}
      eventNames={null}
      metadataProvider={SEGMENTS_PROVIDER}
      onFilter={onFilter}
      onClose={onClose}
    />,
    {
      withUndos: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );

  return { requests, onFilter, onClose };
};

const openSegmentMenu = async (segmentName: string) => {
  const row = screen.getByRole("listitem", { name: segmentName });
  await userEvent.click(
    within(row).getByRole("button", { name: "Segment actions" }),
  );
};

// The list only renders the rows that fit, and jsdom has no layout.
beforeEach(() => {
  mockGetBoundingClientRect();
  process.env.OVERSCAN = "20";
});

afterEach(() => {
  jest.restoreAllMocks();
  delete process.env.OVERSCAN;
});

describe("SegmentsPanel", () => {
  it("lists the table's segments in a region named for them", () => {
    setup();

    const panel = screen.getByRole("region", { name: "Event segments" });
    expect(
      within(panel).getByRole("button", { name: "Discounted" }),
    ).toBeInTheDocument();
    expect(
      within(panel).getByRole("button", { name: "Big orders" }),
    ).toBeInTheDocument();
  });

  it("says when the table has no segments", () => {
    setup({ segments: [] });

    expect(
      screen.getByText("No segments defined on Orders yet."),
    ).toBeInTheDocument();
  });

  it("shows a segment's description and conditions when it's clicked, and hides them when it's clicked again", async () => {
    setup();
    const segmentButton = screen.getByRole("button", { name: "Discounted" });
    expect(segmentButton).toHaveAttribute("aria-expanded", "false");

    await userEvent.click(segmentButton);

    expect(segmentButton).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByText("Orders with a discount")).toBeInTheDocument();
    expect(screen.getByTestId("filter-pill")).toHaveTextContent(
      "Discount is not empty",
    );

    await userEvent.click(segmentButton);

    expect(segmentButton).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("filter-pill")).not.toBeInTheDocument();
  });

  it("has no search box with fewer than 10 segments", () => {
    setup({ segments: createSegments(9) });

    expect(
      screen.queryByRole("textbox", { name: "Search segments" }),
    ).not.toBeInTheDocument();
  });

  it("searches segments by name once there are 10 of them", async () => {
    setup({ segments: createSegments(10) });

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search segments" }),
      "segment 1",
    );

    expect(
      screen.getByRole("button", { name: "Segment 1" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Segment 10" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Segment 2" }),
    ).not.toBeInTheDocument();
  });

  it("says when no segment matches the search", async () => {
    setup({ segments: createSegments(10) });

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search segments" }),
      "purchases",
    );

    expect(screen.getByText("No results for “purchases”")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /^Segment/ }),
    ).not.toBeInTheDocument();
  });

  it("filters by a segment from its menu", async () => {
    const { onFilter } = setup();

    await openSegmentMenu("Big orders");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Filter by this segment/ }),
    );

    expect(onFilter).toHaveBeenCalledTimes(1);
    expect(onFilter).toHaveBeenCalledWith({
      type: "segment",
      segmentId: BIG_ORDERS_SEGMENT.id,
    });
  });

  it("offers only filtering to someone who can't manage segments in Data Studio", async () => {
    setup({ isAdmin: false });

    await openSegmentMenu("Discounted");

    expect(
      await screen.findByRole("menuitem", { name: /Filter by this segment/ }),
    ).toBeInTheDocument();
    expect(screen.getAllByRole("menuitem")).toHaveLength(1);
  });

  it.each([
    ["an unpublished table", false],
    ["a published table", true],
  ])(
    "links someone who can manage segments to the segment in Data Studio, for %s",
    async (_description, isTablePublished) => {
      setup({ isAdmin: true, isTablePublished });
      const params = {
        databaseId: SAMPLE_DB_ID,
        schemaName: "PUBLIC",
        tableId: ORDERS_ID,
        segmentId: DISCOUNTED_ORDERS_SEGMENT.id,
      };

      await openSegmentMenu("Discounted");

      expect(
        await screen.findByRole("menuitem", { name: /Edit in Data Studio/ }),
      ).toHaveAttribute("href", Urls.dataStudioDataModelSegment(params));
      expect(
        screen.getByRole("menuitem", { name: /Revision history/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataStudioDataModelSegmentRevisions(params),
      );
      expect(
        screen.getByRole("menuitem", { name: /Remove segment/ }),
      ).toBeInTheDocument();
    },
  );

  it("removes a segment once it's confirmed", async () => {
    const { requests } = setup({ isAdmin: true });

    await openSegmentMenu("Discounted");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Remove segment/ }),
    );
    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("This segment will be permanently removed."),
    ).toBeInTheDocument();
    expect(requests).toHaveLength(0);

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Remove" }),
    );

    expect(await screen.findByText("Segment removed")).toBeInTheDocument();
    expect(requests).toEqual([
      {
        method: "PUT",
        url: `/api/segment/${DISCOUNTED_ORDERS_SEGMENT.id}`,
        body: expect.objectContaining({ archived: true }),
      },
    ]);
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
  });

  it("says when a segment can't be removed", async () => {
    setup({ isAdmin: true, storedSegments: [] });

    await openSegmentMenu("Discounted");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Remove segment/ }),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Remove",
      }),
    );

    expect(
      await screen.findByText("Failed to remove segment"),
    ).toBeInTheDocument();
  });

  it("closes", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });
});

const createProductsSegment = (
  id: number,
  name: string,
  filters: TestFilterSpec[],
) =>
  createMockSegment({
    id,
    table_id: PRODUCTS_ID,
    name,
    definition: Lib.createTestJsQuery(EVENT_NAMES_PROVIDER, {
      stages: [{ source: { type: "table", id: PRODUCTS_ID }, filters }],
    }),
  });

type EventNamesSetupOpts = {
  values?: FieldValue[];
  isLoading?: boolean;
  shouldSearchOnServer?: boolean;
  segments?: Segment[];
  isAdmin?: boolean;
};

const setupEventNames = ({
  values = [["log_in"], ["subscription_cancelled"]],
  isLoading = false,
  shouldSearchOnServer = false,
  segments = [],
  isAdmin = false,
}: EventNamesSetupOpts = {}) => {
  const eventQuery = getTableQuery(EVENT_NAMES_PROVIDER, PRODUCTS_ID);
  const eventNames = {
    ...createEventNames(eventQuery, values),
    isLoading,
    shouldSearchOnServer,
  };
  const onFilter = jest.fn<void, [SegmentItem]>();

  renderWithProviders(
    <SegmentsPanel
      table={{ ...PRODUCTS_EVENT_TABLE, segments }}
      eventNames={eventNames}
      metadataProvider={EVENT_NAMES_PROVIDER}
      onFilter={onFilter}
      onClose={jest.fn<void, []>()}
    />,
    {
      withUndos: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );

  return { onFilter, eventNames };
};

const openEventMenu = async (label: string) =>
  userEvent.click(
    within(screen.getByRole("listitem", { name: label })).getByRole("button", {
      name: "Event actions",
    }),
  );

const setupSearch = (values: FieldValue[]) =>
  fetchMock.get(
    `path:/api/field/${PRODUCTS.CATEGORY}/search/${PRODUCTS.CATEGORY}`,
    values,
    { name: "search" },
  );

const getSearchedTexts = () =>
  fetchMock.callHistory
    .calls("search")
    .map(({ url }) => new URL(url).searchParams.get("value"));

const searchFor = async (text: string) =>
  userEvent.type(
    screen.getByRole("textbox", { name: "Search segments" }),
    text,
  );

const getItemNames = () =>
  screen.getAllByRole("listitem").map((row) => row.getAttribute("aria-label"));

describe("SegmentsPanel with event names", () => {
  it("lists event names after the segments", () => {
    setupEventNames({
      segments: [createProductsSegment(5, "Pricey", [PRICE_ABOVE_10])],
    });

    expect(getItemNames()).toEqual([
      "Pricey",
      "Log in",
      "Subscription cancelled",
    ]);
  });

  it("lists event names without any segments", () => {
    setupEventNames();

    expect(getItemNames()).toEqual(["Log in", "Subscription cancelled"]);
    expect(screen.queryByText(/No segments defined/)).not.toBeInTheDocument();
  });

  it("leaves out an event name that a segment stands for, but not one it only uses", () => {
    setupEventNames({
      values: [["log_in"], ["purchase"], ["signup"]],
      segments: [
        createProductsSegment(5, "Logged in", [
          createEventNameFilter("log_in"),
        ]),
        createProductsSegment(6, "Pricey purchase", [
          createEventNameFilter("purchase"),
          PRICE_ABOVE_10,
        ]),
      ],
    });

    expect(getItemNames()).toEqual([
      "Logged in",
      "Pricey purchase",
      "Purchase",
      "Signup",
    ]);
  });

  it("lists a segment it can't read, and every event name", () => {
    setupEventNames({
      segments: [
        createMockSegment({
          id: 5,
          table_id: PRODUCTS_ID,
          name: "Unreadable",
          // Not a query, which a definition's type doesn't allow.
          definition: {} as Segment["definition"],
        }),
      ],
    });

    expect(getItemNames()).toEqual([
      "Unreadable",
      "Log in",
      "Subscription cancelled",
    ]);
  });

  it("shows an event name's condition when it's clicked", async () => {
    setupEventNames();

    await userEvent.click(
      screen.getByRole("button", { name: "Subscription cancelled" }),
    );

    expect(screen.getByTestId("filter-pill")).toHaveTextContent(
      "Category is subscription_cancelled",
    );
  });

  it("only offers filtering by an event name to someone who can't manage segments", async () => {
    const { onFilter, eventNames } = setupEventNames();

    await openEventMenu("Log in");
    const filterItem = await screen.findByRole("menuitem", {
      name: /Filter by this event/,
    });
    expect(screen.getAllByRole("menuitem")).toEqual([filterItem]);
    await userEvent.click(filterItem);

    expect(onFilter).toHaveBeenCalledTimes(1);
    expect(onFilter).toHaveBeenCalledWith({
      type: "event-name",
      column: eventNames.column,
      value: "log_in",
    });
  });

  it("saves an event name as a segment", async () => {
    const { requests } = setupSegmentStoreEndpoints([]);
    setupEventNames({ isAdmin: true });

    await openEventMenu("Subscription cancelled");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Save as segment/ }),
    );

    expect(await screen.findByText("Segment created")).toBeInTheDocument();
    expect(requests).toHaveLength(1);
    // What the create endpoint takes.
    const { name, definition } = requests[0].body as CreateSegmentRequest;
    expect(name).toBe("Subscription cancelled");
    expect(
      getFilterNames(Lib.fromJsQuery(EVENT_NAMES_PROVIDER, definition)),
    ).toEqual(["Category is subscription_cancelled"]);
  });

  it("says when an event name can't be saved as a segment", async () => {
    fetchMock.post("path:/api/segment", 500);
    setupEventNames({ isAdmin: true });

    await openEventMenu("Log in");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Save as segment/ }),
    );

    expect(
      await screen.findByText("Failed to create segment"),
    ).toBeInTheDocument();
  });

  it("shows that event names are loading, rather than that there are no segments", () => {
    setupEventNames({ values: [], isLoading: true });

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByText(/No segments defined/)).not.toBeInTheDocument();
  });

  it("renders only the rows of a long list that can be seen", () => {
    setupEventNames({
      values: Array.from(
        { length: 1000 },
        (_, index): FieldValue => [`event_${index}`],
      ),
    });

    expect(getItemNames()).toContain("Event 0");
    expect(getItemNames().length).toBeLessThan(100);
  });

  it.each(["subscription_canc", "Subscription canc"])(
    "finds an event name as it's stored and as it's shown: %s",
    async (searchText) => {
      setupEventNames({
        values: [
          ["subscription_cancelled"],
          ...Array.from(
            { length: 9 },
            (_, index): FieldValue => [`event_${index}`],
          ),
        ],
      });

      await userEvent.type(
        screen.getByRole("textbox", { name: "Search segments" }),
        searchText,
      );

      expect(getItemNames()).toEqual(["Subscription cancelled"]);
    },
  );

  it("doesn't search the database when it has all of the column's names", async () => {
    jest.useFakeTimers();
    try {
      setupSearch([["event_100"]]);
      setupEventNames({
        values: Array.from(
          { length: 10 },
          (_, index): FieldValue => [`event_${index}`],
        ),
      });

      await userEvent
        .setup({ advanceTimers: jest.advanceTimersByTime })
        .type(
          screen.getByRole("textbox", { name: "Search segments" }),
          "event_1",
        );
      await act(() =>
        jest.advanceTimersByTimeAsync(2 * SEARCH_DEBOUNCE_DURATION),
      );

      expect(getItemNames()).toEqual(["Event 1"]);
      expect(getSearchedTexts()).toEqual([]);
    } finally {
      jest.useRealTimers();
    }
  });

  describe("when the column has more names than it lists", () => {
    it("searches the database too", async () => {
      setupSearch([["trial_ended"], ["trial_started"]]);
      setupEventNames({ shouldSearchOnServer: true });

      await searchFor("trial_");

      expect(
        await screen.findByRole("listitem", { name: "Trial started" }),
      ).toBeInTheDocument();
      expect(getItemNames()).toEqual(["Trial ended", "Trial started"]);
      expect(getSearchedTexts()).toEqual(["trial_"]);
    });

    it("lists a name once that it both has and finds", async () => {
      setupSearch([["log_in"], ["log_out"]]);
      setupEventNames({ shouldSearchOnServer: true });

      await searchFor("log");

      expect(
        await screen.findByRole("listitem", { name: "Log out" }),
      ).toBeInTheDocument();
      expect(getItemNames()).toEqual(["Log in", "Log out"]);
    });

    it("leaves out a name it finds that a segment stands for", async () => {
      setupSearch([["purchase"], ["purchase_refunded"]]);
      setupEventNames({
        shouldSearchOnServer: true,
        segments: [
          createProductsSegment(5, "Bought", [
            createEventNameFilter("purchase"),
          ]),
        ],
      });

      await searchFor("purchase");

      expect(
        await screen.findByRole("listitem", { name: "Purchase refunded" }),
      ).toBeInTheDocument();
      expect(getItemNames()).toEqual(["Purchase refunded"]);
    });

    it("says there are no results only once the search is done", async () => {
      setupSearch([]);
      setupEventNames({ shouldSearchOnServer: true });

      await searchFor("purchase");

      expect(screen.queryByText(/No results/)).not.toBeInTheDocument();
      expect(
        await screen.findByText("No results for “purchase”"),
      ).toBeInTheDocument();
      expect(getSearchedTexts()).toEqual(["purchase"]);
    });

    it("shows the stored name of one it finds that looks like one it has", async () => {
      setupSearch([["trial.started"], ["trial_started"]]);
      setupEventNames({
        values: [["trial_started"]],
        shouldSearchOnServer: true,
      });

      await searchFor("trial");

      expect(
        await screen.findByRole("listitem", { name: "trial.started" }),
      ).toBeInTheDocument();
      expect(getItemNames()).toEqual(["Trial started", "trial.started"]);
    });

    it("lists only the names it has once the search is cleared", async () => {
      setupSearch([["purchase"]]);
      setupEventNames({ shouldSearchOnServer: true });
      await searchFor("purchase");
      await screen.findByRole("listitem", { name: "Purchase" });

      await userEvent.clear(
        screen.getByRole("textbox", { name: "Search segments" }),
      );

      expect(getItemNames()).toEqual(["Log in", "Subscription cancelled"]);
    });

    it("says when the search fails", async () => {
      fetchMock.get(
        `path:/api/field/${PRODUCTS.CATEGORY}/search/${PRODUCTS.CATEGORY}`,
        500,
      );
      setupEventNames({ shouldSearchOnServer: true });

      await searchFor("purchase");

      expect(await screen.findByText("An error occurred.")).toBeInTheDocument();
      expect(screen.queryByText(/No results/)).not.toBeInTheDocument();
    });

    it("has only a search box when it lists none", () => {
      setupEventNames({ values: [], shouldSearchOnServer: true });

      expect(
        screen.getByRole("textbox", { name: "Search segments" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(/No segments defined/)).not.toBeInTheDocument();
    });
  });
});
