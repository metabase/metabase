import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import {
  setupCollectionByIdEndpoint,
  setupSearchEndpoints,
  setupSearchErrorEndpoint,
  setupUserRecipientsEndpoint,
} from "__support__/server-mocks";
import {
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
  searchErrorMessage?: string;
  forceEntitySelect?: boolean;
  searchText?: string;
  hasFooter?: boolean;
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
  searchErrorMessage,
  forceEntitySelect = false,
  searchText = "test",
  hasFooter = false,
}: SetupOpts = {}) => {
  setupUserRecipientsEndpoint({ users: [createMockUser()] });
  setupSearchEndpoints(searchResults);
  if (searchErrorMessage !== undefined) {
    setupSearchErrorEndpoint({ message: searchErrorMessage });
  }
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

  await waitForLoaderToBeRemoved();

  return {
    onEntitySelect,
    onFooterSelect,
    router: checkNotNull(router),
  };
};

describe("SearchResults", () => {
  it("should display the empty state when no results are found", async () => {
    await setup({ searchResults: [] });

    expect(screen.getByText("Didn't find anything")).toBeInTheDocument();
  });

  it("should display the error when the search fails, rather than the empty state", async () => {
    await setup({
      searchErrorMessage: "Search is unavailable in this worktree.",
    });

    expect(
      await screen.findByText("Search is unavailable in this worktree."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Didn't find anything")).not.toBeInTheDocument();
  });

  it("should not let the keyboard select the results of an earlier search once a search fails", async () => {
    setupUserRecipientsEndpoint({ users: [createMockUser()] });
    setupSearchEndpoints(TEST_SEARCH_RESULTS);
    setupCollectionByIdEndpoint({ collections: [createMockCollection()] });
    const onEntitySelect = jest.fn();

    function SearchResultsWithInput() {
      const [searchText, setSearchText] = useState("test");
      return (
        <>
          <input
            aria-label="Search"
            value={searchText}
            onChange={(event) => setSearchText(event.target.value)}
          />
          <SearchResults
            searchText={searchText}
            context="search-bar"
            onEntitySelect={onEntitySelect}
          />
        </>
      );
    }

    renderWithProviders(
      <Route path="*" element={<SearchResultsWithInput />} />,
      { withRouter: true },
    );
    expect(await screen.findByText("Test 0")).toBeInTheDocument();

    setupSearchErrorEndpoint({
      status: 503,
      message: "Search is unavailable in this worktree.",
    });
    await userEvent.type(screen.getByLabelText("Search"), "s");

    expect(
      await screen.findByText("Search is unavailable in this worktree."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Test 0")).not.toBeInTheDocument();

    await userEvent.keyboard("{arrowdown}{enter}");

    expect(onEntitySelect).not.toHaveBeenCalled();

    await userEvent.type(screen.getByLabelText("Search"), "{backspace}");
    await waitForLoaderToBeRemoved();
    expect(
      screen.getByText("Search is unavailable in this worktree."),
    ).toBeInTheDocument();

    await userEvent.keyboard("{arrowdown}{enter}");

    expect(onEntitySelect).not.toHaveBeenCalled();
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
