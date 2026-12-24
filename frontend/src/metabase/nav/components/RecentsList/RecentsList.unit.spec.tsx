import { setupRecentViewsEndpoints } from "__support__/server-mocks";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import type { RecentItem } from "metabase-types/api";
import {
  createMockRecentCollectionItem,
  createMockRecentTableItem,
} from "metabase-types/api/mocks";

import { RecentsList } from "./RecentsList";

const recentsData: RecentItem[] = [
  createMockRecentCollectionItem({
    model: "card",
    id: 83,
    timestamp: "2021-08-24T23:50:21.077",
    name: "Question I visited",
    display: "table",
  }),
  createMockRecentCollectionItem({
    model: "dashboard",
    id: 1,
    name: "Dashboard I visited",
    timestamp: "2021-08-24T23:49:34.577",
  }),
  createMockRecentTableItem({
    model: "table",
    id: 4,
    timestamp: "2021-08-24T23:49:34.577",
    name: "table_i_visited",
    display_name: "Table I visited",
  }),
];

type SetupOpts = {
  recents?: RecentItem[];
};

function setup({ recents = recentsData }: SetupOpts = {}) {
  setupRecentViewsEndpoints(recents);

  renderWithProviders(<RecentsList />);
}

describe("RecentsList", () => {
  it("shows the title over a skeleton of the list while the recents load", async () => {
    setup();

    expect(
      screen.getByRole("heading", { name: "Recently viewed" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(screen.queryByText("Question I visited")).not.toBeInTheDocument();

    await waitForLoaderToBeRemoved();

    expect(
      screen.getByRole("heading", { name: "Recently viewed" }),
    ).toBeInTheDocument();
    expect(screen.getByText("Question I visited")).toBeInTheDocument();
  });

  it("shows list of recents", async () => {
    setup();
    await waitForLoaderToBeRemoved();
    expect(screen.getByText("Recently viewed")).toBeInTheDocument();

    const [questionType, dashboardType, tableType] = screen.queryAllByTestId(
      "result-link-wrapper",
    );

    expect(screen.getByText("Question I visited")).toBeInTheDocument();
    expect(questionType).toHaveTextContent("Question");

    expect(screen.getByText("Dashboard I visited")).toBeInTheDocument();
    expect(dashboardType).toHaveTextContent("Dashboard");

    expect(screen.getByText("Table I visited")).toBeInTheDocument();
    expect(tableType).toHaveTextContent("Table");
  });

  it("shows an empty state when there are no recents", async () => {
    setup({ recents: [] });
    await waitForLoaderToBeRemoved();

    expect(screen.getByText("Recently viewed")).toBeInTheDocument();
    expect(screen.getByText("Nothing here")).toBeInTheDocument();
  });
});
