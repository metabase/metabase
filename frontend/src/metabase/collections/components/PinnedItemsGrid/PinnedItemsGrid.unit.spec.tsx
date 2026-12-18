import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupCollectionItemsEndpoint } from "__support__/server-mocks";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Api } from "metabase/api";
import type { OnToggleSelectedWithItem } from "metabase/common/collections/types";
import { defer } from "metabase/utils/promise";
import type {
  Collection,
  CollectionItem,
  ListCollectionItemsResponse,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
} from "metabase-types/api/mocks";

import { PinnedItemsGrid } from "./PinnedItemsGrid";

const mockOnCopy = jest.fn();
const mockOnMove = jest.fn();

const defaultCollection = createMockCollection({
  can_write: true,
  id: 1,
  name: "Collection Foo",
  archived: false,
});

const dashboardItem = createMockCollectionItem({
  id: 1,
  model: "dashboard",
  collection_position: 2,
  name: "Dashboard Foo",
  description: "description foo",
});

const metricItem = createMockCollectionItem({
  id: 1,
  model: "metric",
  collection_position: 1,
  name: "Metric Bar",
});

const questionItem = createMockCollectionItem({
  id: 3,
  model: "card",
  collection_position: 3,
  name: "Question Baz",
});

const modelItem = createMockCollectionItem({
  id: 4,
  model: "dataset",
  collection_position: 4,
  name: "Model Qux",
});

const defaultItems = [dashboardItem, metricItem, questionItem, modelItem];

const isSameItem = (a: CollectionItem, b: CollectionItem) =>
  a.id === b.id && a.model === b.model;

function CollectionSwitcher({
  collections,
}: {
  collections: [Collection, Collection];
}) {
  const [collection, setCollection] = useState(collections[0]);
  return (
    <>
      <button onClick={() => setCollection(collections[1])}>
        Switch collection
      </button>
      <PinnedItemsGrid
        collectionId={collection.id}
        collection={collection}
        onCopy={mockOnCopy}
        onMove={mockOnMove}
        createBookmark={jest.fn()}
        deleteBookmark={jest.fn()}
        selected={[]}
        getIsSelected={() => false}
        onToggleSelected={jest.fn()}
      />
    </>
  );
}

type SetupOpts = {
  items?: CollectionItem[];
  collection?: Collection;
  selected?: CollectionItem[];
  onToggleSelected?: OnToggleSelectedWithItem;
  /** Holds the pinned items until the returned `releasePinnedItems` is called */
  holdPinnedItems?: boolean;
};

function holdPinnedItemsResponse(
  collection: Collection,
  items: CollectionItem[],
) {
  const gate = defer<void>();
  const response: ListCollectionItemsResponse = {
    data: items,
    total: items.length,
    models: null,
    limit: null,
    offset: null,
  };
  fetchMock.modifyRoute(`collection-${collection.id}-items`, {
    response: async () => {
      await gate.promise;
      return response;
    },
  });
  return gate;
}

function setup({
  items = defaultItems,
  collection = defaultCollection,
  selected = [],
  onToggleSelected = jest.fn(),
  holdPinnedItems = false,
}: SetupOpts = {}) {
  mockOnCopy.mockReset();
  mockOnMove.mockReset();

  setupCollectionItemsEndpoint({ collection, collectionItems: items });
  const pinnedItemsGate = holdPinnedItems
    ? holdPinnedItemsResponse(collection, items)
    : undefined;

  const view = renderWithProviders(
    <PinnedItemsGrid
      collectionId={collection.id}
      collection={collection}
      onCopy={mockOnCopy}
      onMove={mockOnMove}
      createBookmark={jest.fn()}
      deleteBookmark={jest.fn()}
      selected={selected}
      getIsSelected={(item) =>
        selected.some((selectedItem) => isSameItem(selectedItem, item))
      }
      onToggleSelected={onToggleSelected}
    />,
    {
      withDND: true,
    },
  );

  return { ...view, releasePinnedItems: () => pinnedItemsGate?.resolve() };
}

describe("PinnedItemsGrid", () => {
  it("should render pinned items of all types in one section", async () => {
    setup();
    const section = within(await screen.findByTestId("pinned-items"));
    expect(section.getByText(dashboardItem.name)).toBeInTheDocument();
    expect(section.getByText(metricItem.name)).toBeInTheDocument();
    expect(section.getByText(questionItem.name)).toBeInTheDocument();
    expect(section.getByText(modelItem.name)).toBeInTheDocument();
  });

  it("should not group items into typed sections", async () => {
    setup();
    await screen.findByTestId("pinned-items");
    expect(screen.queryByText("Metrics")).not.toBeInTheDocument();
    expect(screen.queryByText("Pinned questions")).not.toBeInTheDocument();
    expect(screen.queryByText("Dashboards")).not.toBeInTheDocument();
    expect(screen.queryByText("Documents")).not.toBeInTheDocument();
    expect(screen.queryByText("Models")).not.toBeInTheDocument();
    expect(
      screen.queryByText(/Start new explorations/),
    ).not.toBeInTheDocument();
  });

  it("should render a dashboard and questions of any display in one section without headings", async () => {
    const items = [
      createMockCollectionItem({
        id: 1,
        model: "dashboard",
        name: "Orders in a dashboard",
        collection_position: 1,
      }),
      createMockCollectionItem({
        id: 2,
        model: "card",
        display: "scalar",
        name: "Orders, Count",
        collection_position: 2,
      }),
      createMockCollectionItem({
        id: 3,
        model: "card",
        display: "pivot",
        name: "Pivot table",
        collection_position: 3,
      }),
      createMockCollectionItem({
        id: 4,
        model: "card",
        display: "scalar",
        name: "SQL with parameters",
        fully_parameterized: false,
        collection_position: 4,
      }),
    ];
    setup({ items });

    const section = within(await screen.findByTestId("pinned-items"));
    expect(section.getByText("Orders in a dashboard")).toBeInTheDocument();
    expect(section.getByText("Orders, Count")).toBeInTheDocument();
    expect(section.getByText("Pivot table")).toBeInTheDocument();
    expect(section.getByText("SQL with parameters")).toBeInTheDocument();
    expect(section.getAllByText("A question")).toHaveLength(3);
    expect(section.getAllByText("A dashboard")).toHaveLength(1);
    expect(section.queryByText("Dashboards")).not.toBeInTheDocument();
    expect(section.queryByText("Pinned questions")).not.toBeInTheDocument();
  });

  it("should render items sorted by collection_position across types", async () => {
    setup();
    const names = await screen.findAllByText(
      /Dashboard Foo|Metric Bar|Question Baz|Model Qux/,
    );
    expect(names.map((name) => name.textContent)).toEqual([
      "Metric Bar",
      "Dashboard Foo",
      "Question Baz",
      "Model Qux",
    ]);
  });

  it("should make all cards selectable when an item is selected", async () => {
    const onToggleSelected = jest.fn();

    setup({
      selected: [dashboardItem],
      onToggleSelected,
    });

    const section = within(await screen.findByTestId("pinned-items"));
    expect(section.getAllByRole("checkbox")).toHaveLength(defaultItems.length);
    expect(
      section.getByRole("checkbox", { name: dashboardItem.name }),
    ).toBeChecked();
    expect(
      section.getByRole("checkbox", { name: metricItem.name }),
    ).not.toBeChecked();

    await userEvent.click(
      section.getByRole("checkbox", { name: metricItem.name }),
    );

    expect(onToggleSelected).toHaveBeenCalledWith(metricItem);
  });

  it("should keep cards as links in a read-only collection", async () => {
    setup({
      collection: createMockCollection({
        ...defaultCollection,
        can_write: false,
      }),
      selected: [dashboardItem],
      onToggleSelected: jest.fn(),
    });

    await screen.findByTestId("pinned-items");
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(screen.getAllByRole("link")).toHaveLength(defaultItems.length);
  });

  it("should keep cards as links when selection props are omitted", async () => {
    setup();

    await screen.findByTestId("pinned-items");
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(screen.getAllByRole("link")).toHaveLength(defaultItems.length);
  });

  it("should keep cards as links when the selection is empty", async () => {
    setup({ selected: [], onToggleSelected: jest.fn() });

    await screen.findByTestId("pinned-items");
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(screen.getAllByRole("link")).toHaveLength(defaultItems.length);
  });

  it("hides previous collection's items while next collection's items load", async () => {
    const nextCollection = createMockCollection({
      ...defaultCollection,
      id: 2,
      name: "Collection Bar",
    });
    const nextItem = createMockCollectionItem({
      id: 5,
      model: "dashboard",
      collection_position: 1,
      name: "Dashboard Bar",
    });
    setupCollectionItemsEndpoint({
      collection: defaultCollection,
      collectionItems: defaultItems,
    });
    setupCollectionItemsEndpoint({
      collection: nextCollection,
      collectionItems: [nextItem],
    });
    renderWithProviders(
      <CollectionSwitcher collections={[defaultCollection, nextCollection]} />,
      { withDND: true },
    );
    expect(await screen.findByText(metricItem.name)).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Switch collection" }));

    expect(screen.queryByText(metricItem.name)).not.toBeInTheDocument();
    expect(await screen.findByText(nextItem.name)).toBeInTheDocument();
  });

  it("should preview selection while Shift is held", async () => {
    setup({ selected: [], onToggleSelected: jest.fn() });
    await screen.findByTestId("pinned-items");
    const card = screen.getByRole("link", { name: /Metric Bar/ });

    fireEvent.keyDown(window, { key: "Shift", shiftKey: true });
    await userEvent.hover(card);

    expect(card).toBeInTheDocument();
    expect(screen.getByTestId("pinned-item-checkbox")).not.toBeChecked();

    fireEvent.keyUp(window, { key: "Shift", shiftKey: false });
    expect(
      screen.queryByTestId("pinned-item-checkbox"),
    ).not.toBeInTheDocument();
  });

  describe("while the pinned items load", () => {
    async function releaseHeldPinnedItems(releasePinnedItems: () => void) {
      await act(async () => {
        releasePinnedItems();
        await fetchMock.callHistory.flush();
      });
    }

    async function waitForPinnedItemsRequest() {
      await waitFor(() => {
        expect(
          fetchMock.callHistory.called(
            `path:/api/collection/${defaultCollection.id}/items`,
          ),
        ).toBe(true);
      });
    }

    it("draws a skeleton of the cards pinned when the collection was last seen", async () => {
      const firstVisit = setup();
      expect(await screen.findByTestId("pinned-items")).toBeInTheDocument();
      firstVisit.unmount();

      const { releasePinnedItems } = setup({ holdPinnedItems: true });

      const skeleton = await screen.findByTestId("loading-indicator");
      expect(skeleton).toHaveTextContent("Loading...");
      expect(
        within(skeleton).getAllByRole("link", { hidden: true }),
      ).toHaveLength(defaultItems.length);
      // the cards keep the items' layout, but not their names
      expect(screen.queryByText(metricItem.name)).not.toBeInTheDocument();
      expect(screen.queryByTestId("pinned-items")).not.toBeInTheDocument();

      await releaseHeldPinnedItems(releasePinnedItems);

      const section = within(await screen.findByTestId("pinned-items"));
      expect(section.getByText(metricItem.name)).toBeInTheDocument();
      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
    });

    it("draws no skeleton for a collection it hasn't seen", async () => {
      const { releasePinnedItems } = setup({ holdPinnedItems: true });
      await waitForPinnedItemsRequest();

      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
      expect(screen.queryByTestId("pinned-items")).not.toBeInTheDocument();

      await releaseHeldPinnedItems(releasePinnedItems);

      expect(await screen.findByTestId("pinned-items")).toBeInTheDocument();
    });

    it("draws no skeleton for a collection whose items were all unpinned when last seen", async () => {
      const firstVisit = setup();
      expect(await screen.findByTestId("pinned-items")).toBeInTheDocument();
      setupCollectionItemsEndpoint({
        collection: defaultCollection,
        collectionItems: [],
      });
      act(() => {
        firstVisit.store.dispatch(
          Api.util.invalidateTags([
            { type: "collection", id: `${defaultCollection.id}-items` },
          ]),
        );
      });
      await waitFor(() => {
        expect(screen.queryByTestId("pinned-items")).not.toBeInTheDocument();
      });
      firstVisit.unmount();
      fetchMock.callHistory.clear();

      const { releasePinnedItems } = setup({ holdPinnedItems: true });
      await waitForPinnedItemsRequest();

      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();

      await releaseHeldPinnedItems(releasePinnedItems);

      expect(await screen.findByTestId("pinned-items")).toBeInTheDocument();
    });
  });
});
