import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupSearchEndpoints,
  setupUserRecipientsEndpoint,
} from "__support__/server-mocks";
import {
  fireEvent,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import type { SearchResult } from "metabase-types/api";
import {
  createMockCollection,
  createMockSearchResult,
  createMockUser,
} from "metabase-types/api/mocks";

import { SearchResults } from "./SearchResults";

// Every test here waits out the real search debounce, which is 500ms of idling
// per test and nothing else. The debounce has no behaviour these tests assert.
jest.mock("metabase/utils/constants", () => ({
  ...jest.requireActual("metabase/utils/constants"),
  SEARCH_DEBOUNCE_DURATION: 0,
}));

type SetupOpts = {
  searchResults?: SearchResult[];
  forceEntitySelect?: boolean;
  searchText?: string;
  hasFooter?: boolean;
  waitForResults?: boolean;
};

const TEST_SEARCH_RESULTS = [1, 2, 3].map((id, index) =>
  createMockSearchResult({
    id,
    name: `Test ${index}`,
    description: `Test description ${index}`,
  }),
);
const setup = async ({
  searchResults = TEST_SEARCH_RESULTS,
  forceEntitySelect = false,
  searchText = "test",
  hasFooter = false,
  waitForResults = true,
}: SetupOpts = {}) => {
  setupUserRecipientsEndpoint({ users: [createMockUser()] });
  setupSearchEndpoints(searchResults);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection()],
  });

  const onEntitySelect = jest.fn();
  const onFooterSelect = jest.fn();

  const { router } = renderWithProviders(
    <Route
      path="*"
      element={
        <SearchResults
          onEntitySelect={onEntitySelect}
          forceEntitySelect={forceEntitySelect}
          searchText={searchText}
          context="search-bar"
          renderFooter={
            hasFooter
              ? ({ total, isSelected }) => (
                  <div data-testid="footer" data-selected={isSelected}>
                    {total}
                  </div>
                )
              : undefined
          }
          onFooterSelect={onFooterSelect}
        />
      }
    />,
    {
      withRouter: true,
    },
  );

  if (waitForResults) {
    await waitForLoaderToBeRemoved();
  }

  return {
    onEntitySelect,
    onFooterSelect,
    router: checkNotNull(router),
  };
};

describe("SearchResults", () => {
  it("should show a skeleton in place of the results while searching", async () => {
    await setup({ waitForResults: false });

    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();

    await waitForLoaderToBeRemoved();

    expect(
      screen.getAllByRole("heading").map((title) => title.textContent),
    ).toEqual(TEST_SEARCH_RESULTS.map(({ name }) => name));
  });

  it("should not let the keyboard select the placeholder rows shown while searching", async () => {
    const { router, onEntitySelect } = await setup({ waitForResults: false });

    fireEvent.keyDown(window, { key: "ArrowDown" });
    fireEvent.keyDown(window, { key: "Enter" });

    // still searching, so these are the placeholder rows
    expect(screen.getByRole("status")).toBeInTheDocument();
    const placeholderRows = screen.getAllByTestId("search-result-item");
    expect(placeholderRows.length).toBeGreaterThan(0);
    for (const row of placeholderRows) {
      expect(row).toHaveAttribute("data-is-selected", "false");
    }
    expect(onEntitySelect).not.toHaveBeenCalled();
    expect(router.location.pathname).toEqual("/");
  });

  it("should display the empty state when no results are found", async () => {
    await setup({ searchResults: [] });

    expect(screen.getByText("Didn't find anything")).toBeInTheDocument();
  });

  it("should display results when results are found", async () => {
    await setup();

    expect(screen.getAllByTestId("search-result-item")).toHaveLength(
      TEST_SEARCH_RESULTS.length,
    );

    for (const { name } of TEST_SEARCH_RESULTS) {
      expect(screen.getByText(name)).toBeInTheDocument();
    }
  });

  it("should allow for keyboard navigation through the results", async () => {
    await setup();

    for (const { name } of TEST_SEARCH_RESULTS) {
      await userEvent.keyboard("{arrowdown}");

      const resultItems = await screen.findAllByTestId("search-result-item");

      const filteredElement = resultItems.find((element) =>
        element.textContent?.includes(name),
      );
      expect(filteredElement).toHaveAttribute("data-is-selected", "true");
    }
  });

  it("should trigger the onEntitySelect callback when forceEntitySelect=true and an entity is selected", async () => {
    const { router, onEntitySelect } = await setup({
      forceEntitySelect: true,
    });

    await userEvent.click(screen.getByText(TEST_SEARCH_RESULTS[0].name));

    expect(onEntitySelect).toHaveBeenCalled();
    expect(onEntitySelect.mock.lastCall[0].name).toEqual(
      TEST_SEARCH_RESULTS[0].name,
    );
    expect(onEntitySelect.mock.lastCall[0].description).toEqual(
      TEST_SEARCH_RESULTS[0].description,
    );
    expect(router.location.pathname).toEqual("/");
  });

  it("should redirect to entity URL when forceEntitySelect=false and an entity is selected", async () => {
    const { router, onEntitySelect } = await setup({
      forceEntitySelect: false,
    });

    await userEvent.click(screen.getByText(TEST_SEARCH_RESULTS[0].name));

    expect(onEntitySelect).not.toHaveBeenCalled();
    expect(router.location.pathname).toEqual("/question/1-test-0");
  });

  it("should redirect to URL when the entity is an indexed-entity type", async () => {
    const indexedEntityResult = createMockSearchResult({
      id: 1,
      name: "Test",
      description: "Test description",
      model: "indexed-entity",
    });

    const { router, onEntitySelect } = await setup({
      searchResults: [indexedEntityResult],
    });
    await userEvent.click(screen.getByText(indexedEntityResult.name));

    expect(onEntitySelect).toHaveBeenCalled();
    expect(onEntitySelect.mock.lastCall[0].name).toEqual(
      indexedEntityResult.name,
    );
    expect(onEntitySelect.mock.lastCall[0].description).toEqual(
      indexedEntityResult.description,
    );
    expect(router.location.pathname).toEqual("/");
  });

  it("should render the footer with the total number of results", async () => {
    await setup({ hasFooter: true });

    expect(screen.getByTestId("footer")).toHaveTextContent(
      TEST_SEARCH_RESULTS.length.toString(),
    );
  });

  it("should select the footer with the keyboard after the last result", async () => {
    const { onEntitySelect, onFooterSelect } = await setup({ hasFooter: true });

    await userEvent.keyboard("{arrowup}");
    expect(screen.getByTestId("footer")).toHaveAttribute(
      "data-selected",
      "true",
    );
    await userEvent.keyboard("{enter}");

    expect(onFooterSelect).toHaveBeenCalledTimes(1);
    expect(onEntitySelect).not.toHaveBeenCalled();
  });

  it("should not render the footer without results", async () => {
    await setup({ searchResults: [], hasFooter: true });

    expect(screen.queryByTestId("footer")).not.toBeInTheDocument();
  });

  it("should only call the /api/user/recipients endpoint once even if there are multiple search results", async () => {
    await setup();
    expect(
      fetchMock.callHistory.calls("path:/api/user/recipients").length,
    ).toBe(1);
  });
});
