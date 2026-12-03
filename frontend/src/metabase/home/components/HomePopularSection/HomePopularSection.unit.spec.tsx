import { setupPopularItemsEndpoints } from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { activityApi } from "metabase/api";
import type { PopularItem } from "metabase-types/api";
import { createMockPopularCollectionItem } from "metabase-types/api/mocks";

import { HomePopularSection } from "./HomePopularSection";

interface SetupOpts {
  popularItems: PopularItem[];
}

const samplePopularItems = [
  createMockPopularCollectionItem({
    model: "dashboard",
    name: "Metrics",
  }),
  createMockPopularCollectionItem({
    id: 2,
    model: "dashboard",
    name: "Revenue",
  }),
  createMockPopularCollectionItem({
    model: "card",
    name: "Orders",
  }),
];
const setup = async ({ popularItems }: SetupOpts) => {
  setupPopularItemsEndpoints(popularItems);
  const view = renderWithProviders(<HomePopularSection />);
  await waitForLoaderToBeRemoved();
  return view;
};

describe("HomePopularSection", () => {
  it("should render a list of items of the same type", async () => {
    await setup({
      popularItems: samplePopularItems.slice(0, 2),
    });

    expect(screen.getByText(/popular dashboards/)).toBeInTheDocument();
  });

  it("keeps focus on the same item when popularity changes", async () => {
    const { store } = await setup({ popularItems: samplePopularItems });
    screen.getByRole("link", { name: /Metrics/ }).focus();

    await act(async () => {
      await store.dispatch(
        activityApi.util.upsertQueryData("listPopularItems", undefined, [
          samplePopularItems[2],
          samplePopularItems[1],
          samplePopularItems[0],
        ]),
      );
    });

    await waitFor(() =>
      expect(screen.getAllByRole("link")[0]).toHaveTextContent("Orders"),
    );
    expect(screen.getByRole("link", { name: /Metrics/ })).toHaveFocus();
  });

  it("should render a list of items of different types", async () => {
    await setup({
      popularItems: samplePopularItems,
    });

    expect(screen.getByText(/popular items/)).toBeInTheDocument();
  });
});
