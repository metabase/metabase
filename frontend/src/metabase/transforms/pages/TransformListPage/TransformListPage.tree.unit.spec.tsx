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
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { transformApi } from "metabase/api/transform";
import { Route } from "metabase/router";
import type { Collection, Transform } from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockTokenFeatures,
  createMockTransform,
  createMockTransformTarget,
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
  const { store } = renderWithProviders(
    <Route path={path} element={<TransformListPage />} />,
    {
      storeInitialState: state,
      withRouter: true,
      initialRoute: path,
    },
  );

  await waitForLoaderToBeRemoved();
  return { store };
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

  describe("collections", () => {
    it("keeps the folder menu open when a refresh changes transform permissions", async () => {
      const folder = createMockCollection({
        id: 10,
        name: "Analytics",
        namespace: "transforms",
        can_write: true,
      });
      const transform = createMockTransform({
        id: 1,
        name: "Orders transform",
        source_type: "mbql",
        collection_id: 10,
        can_write: true,
      });
      const { store } = await setup({
        collections: [folder],
        transforms: [transform],
      });

      await userEvent.click(await within(getList()).findByText("Analytics"));
      expect(await screen.findByText("Orders transform")).toBeInTheDocument();
      await userEvent.click(
        screen.getByRole("button", { name: "Collection options" }),
      );
      expect(
        await screen.findByRole("menuitem", { name: /Delete/ }),
      ).toBeVisible();

      await act(async () => {
        await store.dispatch(
          transformApi.util.upsertQueryData("listTransforms", {}, [
            {
              ...transform,
              name: "Renamed transform",
              can_write: false,
              target: createMockTransformTarget({ type: "table-incremental" }),
            },
          ]),
        );
      });

      const refreshedRow = await screen.findByRole("row", {
        name: /Renamed transform/,
      });
      expect(
        within(refreshedRow).getByRole("img", { name: "warning icon" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Edit collection details/ }),
      ).toBeVisible();
      expect(
        screen.queryByRole("menuitem", { name: /Delete/ }),
      ).not.toBeInTheDocument();
    });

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
