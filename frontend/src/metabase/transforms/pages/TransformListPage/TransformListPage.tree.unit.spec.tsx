import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionTreeEndpoint,
  setupDatabaseListEndpoint,
  setupListTransformsEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import type { Collection, Transform } from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockTokenFeatures,
  createMockTransform,
} from "metabase-types/api/mocks";

import { TransformListPage } from "./TransformListPage";

// This spec renders the real TreeTable (TransformListPage.unit.spec.tsx mocks it),
// so it covers the client-side search filter, folder expansion and column sorting.

type SetupOpts = {
  collections: Collection[];
  transforms: Transform[];
  delay?: number;
};

async function setup({ collections, transforms, delay }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 40 });
  setupEnterprisePlugins();
  setupCollectionTreeEndpoint(collections, {
    namespace: "transforms",
    delay,
  });
  setupListTransformsEndpoint(transforms, { delay });
  setupDatabaseListEndpoint([
    createMockDatabase({ id: 1, transforms_permissions: "write" }),
  ]);
  setupUserMetabotPermissionsEndpoint();

  const state = createMockState({
    settings: mockSettings({
      "transforms-enabled": true,
      "token-features": createMockTokenFeatures({
        "transforms-basic": true,
        "transforms-python": true,
        advanced_permissions: true,
      }),
    }),
  });

  const path = "/transforms";
  renderWithProviders(<Route path={path} element={<TransformListPage />} />, {
    storeInitialState: state,
    withRouter: true,
    initialRoute: path,
  });

  await waitForLoaderToBeRemoved();
}

const getList = () => screen.getByTestId("transforms-list");

const getRowNames = () =>
  within(getList())
    .queryAllByTestId("tree-node-name")
    .map((node) => node.textContent?.trim());

const getSearchInput = () => screen.getByPlaceholderText("Search...");

describe("TransformListPage (tree table)", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("search", () => {
    const ANALYTICS_ID = 11;
    const analytics = createMockCollection({
      id: ANALYTICS_ID,
      name: "Analytics",
      namespace: "transforms",
    });
    const transforms = [
      createMockTransform({
        id: 1,
        name: "Alpha Transform",
        collection_id: null,
        target: {
          type: "table",
          database: 1,
          schema: "public",
          name: "alpha_output",
        },
      }),
      createMockTransform({
        id: 2,
        name: "Beta Transform",
        collection_id: ANALYTICS_ID,
        target: {
          type: "table",
          database: 1,
          schema: "public",
          name: "beta_output",
        },
      }),
    ];

    it("filters transforms by name on the client", async () => {
      await setup({ collections: [analytics], transforms });
      expect(
        await within(getList()).findByText("Alpha Transform"),
      ).toBeInTheDocument();
      expect(within(getList()).getByText("Analytics")).toBeInTheDocument();

      await userEvent.type(getSearchInput(), "alpha");

      const rows = within(getList()).getAllByRole("row");
      expect(rows).toHaveLength(1);
      expect(within(rows[0]).getByText("Alpha Transform")).toBeInTheDocument();
      expect(
        within(getList()).queryByText("Beta Transform"),
      ).not.toBeInTheDocument();
      expect(
        within(getList()).queryByText("Analytics"),
      ).not.toBeInTheDocument();
      // The search is client-side: the list is not refetched with a query.
      expect(
        fetchMock.callHistory.calls("path:/api/transform", { method: "GET" }),
      ).toHaveLength(1);

      // "beta transform" only matches the name, not the output table.
      await userEvent.clear(getSearchInput());
      await userEvent.type(getSearchInput(), "beta transform");
      expect(getRowNames()).toEqual(["Analytics", "Beta Transform"]);
    });

    it("filters transforms by output table name and shows their collection", async () => {
      await setup({ collections: [analytics], transforms });
      expect(
        await within(getList()).findByText("Alpha Transform"),
      ).toBeInTheDocument();
      // Collapsed folder: its transform is not rendered before searching.
      expect(
        within(getList()).queryByText("Beta Transform"),
      ).not.toBeInTheDocument();

      await userEvent.type(getSearchInput(), "beta_output");

      expect(getRowNames()).toEqual(["Analytics", "Beta Transform"]);
      expect(
        within(getList()).queryByText("Alpha Transform"),
      ).not.toBeInTheDocument();

      await userEvent.clear(getSearchInput());
      expect(
        within(getList()).getByText("Alpha Transform"),
      ).toBeInTheDocument();
    });

    it("still filters when the data arrives late", async () => {
      await setup({ collections: [analytics], transforms, delay: 300 });
      expect(
        await within(getList()).findByText("Alpha Transform"),
      ).toBeInTheDocument();

      await userEvent.type(getSearchInput(), "beta_output");

      expect(getRowNames()).toEqual(["Analytics", "Beta Transform"]);
      expect(
        within(getList()).queryByText("Alpha Transform"),
      ).not.toBeInTheDocument();
    });
  });

  describe("folder rows", () => {
    const FINANCE_ID = 31;
    const finance = createMockCollection({
      id: FINANCE_ID,
      name: "Finance",
      namespace: "transforms",
    });
    const owner = (id: number) => ({
      id,
      email: `sam${id}@example.com`,
      first_name: "Sam",
      last_name: "Lee",
    });
    const target = (name: string) => ({
      type: "table" as const,
      database: 1,
      schema: "public",
      name,
    });
    const transforms = [
      createMockTransform({
        id: 1,
        name: "Revenue first",
        collection_id: FINANCE_ID,
        owner: owner(1),
        target: target("revenue_first"),
        // Later in time, though "2026-03-06…" below sorts later as a string
        updated_at: "2026-03-05T12:00:00Z",
      }),
      createMockTransform({
        id: 2,
        name: "Revenue second",
        collection_id: FINANCE_ID,
        owner: owner(2),
        target: target("revenue_second"),
        updated_at: "2026-03-06T01:00:00+14:00",
      }),
      createMockTransform({
        id: 3,
        name: "Revenue unowned",
        collection_id: FINANCE_ID,
        owner: null,
        owner_email: null,
        target: target("revenue_unowned"),
        updated_at: "2026-03-01T12:00:00Z",
      }),
    ];

    const getRow = (name: string) => {
      const row = within(getList())
        .getAllByRole("row")
        .find((row) => within(row).queryByText(name) != null);
      if (!row) {
        throw new Error(`No row for ${name}`);
      }
      return row;
    };

    const getCellTexts = (name: string) =>
      within(getRow(name))
        .getAllByRole("gridcell")
        .map((cell) => cell.textContent);

    it("summarizes the transforms below a folder", async () => {
      await setup({ collections: [finance], transforms });
      await userEvent.click(await within(getList()).findByText("Finance"));

      const [, outputTables, owners, updatedAt] = getCellTexts("Finance");
      expect(outputTables).toBe("3 tables");
      // The two owners share a name, and the unowned transform isn't counted
      expect(owners).toBe("2 owners");
      expect(updatedAt).toBe(getCellTexts("Revenue first")[3]);
      expect(updatedAt).not.toBe(getCellTexts("Revenue second")[3]);

      expect(getCellTexts("Revenue unowned")[2]).toBe("None");
    });

    it("summarizes only the transforms that match the search", async () => {
      await setup({ collections: [finance], transforms });
      await within(getList()).findByText("Finance");

      await userEvent.type(getSearchInput(), "revenue first");

      const [, outputTables, owners] = getCellTexts("Finance");
      expect(outputTables).toBe("1 table");
      expect(owners).toBe("1 owner");
    });
  });

  describe("collections", () => {
    it("shows a transform inside its collection after expanding it", async () => {
      const ANALYTICS_ID = 12;
      const analytics = createMockCollection({
        id: ANALYTICS_ID,
        name: "Analytics",
        namespace: "transforms",
      });
      await setup({
        collections: [
          createMockCollection({
            id: 13,
            name: "Other",
            namespace: "transforms",
          }),
          analytics,
        ],
        transforms: [
          createMockTransform({
            id: 5,
            name: "Analytics Transform",
            collection_id: ANALYTICS_ID,
          }),
        ],
      });

      // wait for the collection row before checking that its transform is hidden
      const analyticsRow = await within(getList()).findByText("Analytics");
      expect(
        within(getList()).queryByText("Analytics Transform"),
      ).not.toBeInTheDocument();

      await userEvent.click(analyticsRow);

      expect(getRowNames()).toEqual([
        "Other",
        "Analytics",
        "Analytics Transform",
        "Python library",
      ]);
    });
  });

  describe("sorting", () => {
    const REPORTS_ID = 21;
    const reports = createMockCollection({
      id: REPORTS_ID,
      name: "Reports",
      namespace: "transforms",
    });
    const transforms = [
      createMockTransform({
        id: 1,
        name: "Zebra Transform",
        collection_id: null,
        target: {
          type: "table",
          database: 1,
          schema: "public",
          name: "zebra_output",
        },
      }),
      createMockTransform({
        id: 2,
        name: "Alpha Transform",
        collection_id: REPORTS_ID,
        target: {
          type: "table",
          database: 1,
          schema: "public",
          name: "alpha_output",
        },
      }),
      createMockTransform({
        id: 3,
        name: "Middle Transform",
        collection_id: null,
        target: {
          type: "table",
          database: 1,
          schema: "public",
          name: "middle_output",
        },
      }),
    ];

    it("sorts transforms by name and output table in both directions", async () => {
      await setup({ collections: [reports], transforms });

      await userEvent.click(await within(getList()).findByText("Reports"));
      expect(getRowNames()).toEqual([
        "Reports",
        "Alpha Transform",
        "Zebra Transform",
        "Middle Transform",
        "Python library",
      ]);

      await userEvent.click(within(getList()).getByText("Name"));
      expect(getRowNames()).toEqual([
        "Middle Transform",
        "Python library",
        "Reports",
        "Alpha Transform",
        "Zebra Transform",
      ]);

      await userEvent.click(within(getList()).getByText("Name"));
      expect(getRowNames()).toEqual([
        "Zebra Transform",
        "Reports",
        "Alpha Transform",
        "Python library",
        "Middle Transform",
      ]);

      await userEvent.click(within(getList()).getByText("Output table"));
      expect(getRowNames()).toEqual([
        "Reports",
        "Alpha Transform",
        "Python library",
        "Middle Transform",
        "Zebra Transform",
      ]);

      await userEvent.click(within(getList()).getByText("Output table"));
      expect(getRowNames()).toEqual([
        "Zebra Transform",
        "Middle Transform",
        "Reports",
        "Alpha Transform",
        "Python library",
      ]);
    });
  });
});
