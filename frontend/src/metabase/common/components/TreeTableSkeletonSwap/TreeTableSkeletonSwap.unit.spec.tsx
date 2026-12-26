import { renderWithProviders, screen } from "__support__/ui";
import { createMockUser } from "metabase-types/api/mocks";

import { TreeTableSkeletonSwap } from "./TreeTableSkeletonSwap";

type SetupOpts = {
  loading: boolean;
  rowCount?: number;
  memoryKey?: string;
  route?: string;
};

/** Renders the table on a page; each call is one visit to that page. */
function setup({
  loading,
  rowCount = 0,
  memoryKey,
  route = "/tables",
}: SetupOpts) {
  return renderWithProviders(
    <TreeTableSkeletonSwap
      loading={loading}
      rowCount={rowCount}
      memoryKey={memoryKey}
    >
      <div>Loaded table</div>
    </TreeTableSkeletonSwap>,
    {
      withRouter: true,
      initialRoute: route,
      storeInitialState: { currentUser: createMockUser() },
    },
  );
}

/** Rows drawn by the skeleton, leaving out its header row. */
const getSkeletonRowCount = () =>
  screen.getByTestId("tree-table-skeleton").childElementCount - 1;

describe("TreeTableSkeletonSwap", () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  it("announces the table as loading while it loads", () => {
    setup({ loading: true });

    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(screen.getByTestId("tree-table-skeleton")).toBeInTheDocument();
    expect(screen.queryByText("Loaded table")).not.toBeInTheDocument();
  });

  it("shows the table once loaded", () => {
    setup({ loading: false, rowCount: 3 });

    expect(screen.getByText("Loaded table")).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("draws a typical number of rows on a first visit", () => {
    setup({ loading: true });

    expect(getSkeletonRowCount()).toBe(8);
  });

  it("draws as many rows as the table had on the last visit to the page", () => {
    setup({ loading: false, rowCount: 3 }).unmount();

    setup({ loading: true });

    expect(getSkeletonRowCount()).toBe(3);
  });

  it("draws no more rows than fit on a screen", () => {
    setup({ loading: false, rowCount: 500 }).unmount();

    setup({ loading: true });

    expect(getSkeletonRowCount()).toBe(20);
  });

  it("holds the room of the empty state for a table that was empty", () => {
    setup({ loading: false, rowCount: 0 }).unmount();

    setup({ loading: true });

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("tree-table-skeleton")).not.toBeInTheDocument();
  });

  it("keeps the memory of each table on a page apart", () => {
    setup({ loading: false, rowCount: 3, memoryKey: "first" }).unmount();

    setup({ loading: true, memoryKey: "second" });

    expect(getSkeletonRowCount()).toBe(8);
  });

  it("keeps the memory of each page apart", () => {
    setup({ loading: false, rowCount: 3, route: "/tables" }).unmount();

    setup({ loading: true, route: "/other-tables" });

    expect(getSkeletonRowCount()).toBe(8);
  });
});
