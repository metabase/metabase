import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCardCreateEndpoint } from "__support__/server-mocks";
import { act, screen, waitFor, within } from "__support__/ui";
import { cardApi } from "metabase/api";
import { createMockCard, createMockCollection } from "metabase-types/api/mocks";

import {
  createChildCollection,
  createLibraryCollection,
  setup,
  setupLibraryEndpoints,
} from "./setup";

describe("LibrarySection", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    fetchMock.removeRoutes();
    fetchMock.clearHistory();
  });

  describe("rendering", () => {
    it("should render library subcollections", async () => {
      const libraryCollection = createLibraryCollection({
        children: [createChildCollection({ name: "Metrics" })],
      });
      await setup({ collections: [libraryCollection] });

      await waitFor(() => {
        expect(screen.getByText("Metrics")).toBeInTheDocument();
      });
    });

    it("should render custom icons for library sections with promoted children", async () => {
      const libraryCollection = createLibraryCollection();
      const dataCollection = createChildCollection({
        id: 10,
        name: "Data Child",
        type: "library-data",
        is_library_root: false,
      });
      const metricsCollection = createChildCollection({
        id: 11,
        name: "Metrics Child",
        type: "library-metrics",
        is_library_root: false,
      });

      await setup({
        collections: [libraryCollection, dataCollection, metricsCollection],
      });

      await waitFor(() => {
        expect(screen.getByText("Data")).toBeInTheDocument();
        expect(screen.getByText("Metrics")).toBeInTheDocument();
      });

      expect(screen.getByLabelText("table icon")).toBeInTheDocument();
      expect(screen.getByLabelText("metric icon")).toBeInTheDocument();
    });

    it("should not render library without content", async () => {
      const libraryCollection = createLibraryCollection({
        below: undefined,
        children: [
          createChildCollection({ here: undefined, below: undefined }),
        ],
      });
      await setup({ collections: [libraryCollection] });

      expect(
        screen.queryByRole("section", { name: "Library" }),
      ).not.toBeInTheDocument();
    });

    it("should hide library subcollections without content", async () => {
      const libraryCollection = createLibraryCollection({
        children: [
          createChildCollection({
            id: 10,
            name: "Data",
            type: "library-data",
            here: ["table"],
            below: undefined,
          }),
          createChildCollection({
            id: 11,
            name: "Metrics",
            type: "library-metrics",
            here: undefined,
            below: undefined,
          }),
        ],
      });
      await setup({ collections: [libraryCollection] });

      expect(await screen.findByText("Data")).toBeInTheDocument();
      expect(screen.queryByText("Metrics")).not.toBeInTheDocument();
    });

    it("should expand library collections to their children with content", async () => {
      const libraryCollection = createLibraryCollection({
        children: [
          createChildCollection({
            id: 10,
            name: "Data",
            type: "library-data",
            here: undefined,
            below: ["table"],
            children: [
              createChildCollection({
                id: 12,
                name: "Sales",
                type: "library-data",
                is_library_root: false,
                location: "/1/10/",
                here: ["table"],
                below: undefined,
              }),
              createChildCollection({
                id: 13,
                name: "Empty",
                type: "library-data",
                is_library_root: false,
                location: "/1/10/",
                here: undefined,
                below: undefined,
              }),
            ],
          }),
        ],
      });
      await setup({ collections: [libraryCollection] });

      await userEvent.click(
        within(await screen.findByRole("treeitem", { name: "Data" })).getByRole(
          "button",
          { name: "Expand" },
        ),
      );

      expect(
        await screen.findByRole("treeitem", { name: "Sales" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("treeitem", { name: "Empty" }),
      ).not.toBeInTheDocument();
    });

    it("should not expand library collections without content below", async () => {
      const libraryCollection = createLibraryCollection({
        children: [
          createChildCollection({
            id: 10,
            name: "Data",
            type: "library-data",
            here: ["collection", "table"],
            below: undefined,
            children: [
              createChildCollection({
                id: 12,
                name: "Empty",
                type: "library-data",
                is_library_root: false,
                location: "/1/10/",
                here: undefined,
                below: undefined,
              }),
            ],
          }),
        ],
      });
      await setup({ collections: [libraryCollection] });

      expect(
        within(
          await screen.findByRole("treeitem", { name: "Data" }),
        ).queryByRole("button", { name: "Expand" }),
      ).not.toBeInTheDocument();
    });

    it("should render readable library sections from root items without readable library", async () => {
      await setup({
        collections: [
          createChildCollection({
            id: 10,
            name: "Data",
            type: "library-data",
            location: "/1/",
            effective_location: "/",
            here: ["table"],
            below: undefined,
          }),
          createChildCollection({
            id: 11,
            name: "Metrics",
            location: "/1/",
            effective_location: "/",
          }),
        ],
      });

      const section = await screen.findByRole("section", { name: "Library" });
      expect(
        within(section).getByRole("treeitem", { name: "Data" }),
      ).toBeInTheDocument();
      expect(
        within(section).getByRole("treeitem", { name: "Metrics" }),
      ).toBeInTheDocument();
    });

    it("should group readable library collections under their section without readable library or section", async () => {
      await setup({
        collections: [
          createChildCollection({
            id: 12,
            name: "Team metrics",
            is_library_root: false,
            location: "/1/10/",
            effective_location: "/",
          }),
        ],
      });

      const section = await screen.findByRole("section", { name: "Library" });
      await userEvent.click(
        within(
          within(section).getByRole("treeitem", { name: "Metrics" }),
        ).getByRole("button", { name: "Expand" }),
      );

      expect(
        within(section).getByRole("treeitem", { name: "Team metrics" }),
      ).toBeInTheDocument();
    });

    it("should not render when no library collection exists", async () => {
      const regularCollection = createMockCollection({
        id: 2,
        name: "Regular",
        type: null,
      });
      await setup({ collections: [regularCollection] });

      expect(screen.queryByText("Library")).not.toBeInTheDocument();
    });
  });

  describe("card writes", () => {
    it("should show library section after metric is created in its metrics collection", async () => {
      const { store } = await setup({
        collections: [
          createLibraryCollection({
            below: undefined,
            children: [
              createChildCollection({ here: undefined, below: undefined }),
            ],
          }),
        ],
      });
      expect(
        screen.queryByRole("section", { name: "Library" }),
      ).not.toBeInTheDocument();

      const metricsCollection = createChildCollection({
        here: ["metric"],
        below: undefined,
      });
      fetchMock.removeRoutes();
      setupLibraryEndpoints([
        createLibraryCollection({
          below: ["metric"],
          children: [metricsCollection],
        }),
      ]);
      setupCardCreateEndpoint({ collections: [metricsCollection] });
      const metric = createMockCard({
        name: "Revenue",
        type: "metric",
        collection_id: metricsCollection.id,
      });
      await act(async () => {
        await store.dispatch(
          cardApi.endpoints.createCard.initiate({
            name: metric.name,
            type: metric.type,
            display: metric.display,
            dataset_query: metric.dataset_query,
            visualization_settings: metric.visualization_settings,
            collection_id: metric.collection_id,
          }),
        );
      });

      const section = await screen.findByRole("section", { name: "Library" });
      expect(
        within(section).getByRole("treeitem", { name: "Metrics" }),
      ).toBeInTheDocument();
    });
  });
});
