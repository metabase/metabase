export function getSearchBar() {
  return cy.findByPlaceholderText("Search…");
}

/**
 * Search results that have loaded and are shown. While results load, the
 * search page shows a skeleton measured from sample results, and once they
 * load it lays them out unseen under the skeleton before fading them in. Both
 * happen inside a region marked `aria-busy`, so neither the sample results nor
 * the ones still fading in match.
 */
const LOADED_RESULT_SELECTOR =
  '[data-testid="search-result-item"]:not([aria-busy="true"] *)';

/**
 * Gets the search results that have loaded and are shown, leaving out a
 * loading skeleton's sample results. Like `cy.get`, it waits for at least one.
 */
export function getSearchResults() {
  return cy.get(LOADED_RESULT_SELECTOR);
}

/**
 * Checks the search results against expectedSearchValues, including descriptions,
 * collection names, and timestamps, depending on the given data.
 *
 * @param {Object} options - Options for the test.
 * @param {Object[]} options.expectedSearchResults - An array of search result items to compare against.
 * @param {string} options.expectedSearchResults[].name - The name of the search result item.
 * @param {string} options.expectedSearchResults[].description - The description of the search result item.
 * @param {string} options.expectedSearchResults[].collection - The collection label of the search result item.
 * @param {string} options.expectedSearchResults[].timestamp - The timestamp label of the search result item .
 * @param {boolean} [strict=true] - Whether to check if the contents AND length of search results are the same
 */
export function expectSearchResultContent({
  expectedSearchResults,
  strict = true,
}) {
  if (strict) {
    // Check if the length of the search results is the same as the expected length
    getSearchResults().should("have.length", expectedSearchResults.length);
  }

  for (const expectedSearchResult of expectedSearchResults) {
    cy.contains(LOADED_RESULT_SELECTOR, expectedSearchResult.name).within(
      () => {
        cy.findByTestId("search-result-item-name").findByText(
          expectedSearchResult.name,
        );

        if (expectedSearchResult.description) {
          cy.findByTestId("result-description").findByText(
            expectedSearchResult.description,
          );
        }

        if (expectedSearchResult.collection) {
          cy.findAllByTestId("result-link-wrapper")
            .first()
            .should("contain.text", expectedSearchResult.collection);
        }
        if (expectedSearchResult.timestamp) {
          cy.findByTestId("revision-history-text").findByText(
            expectedSearchResult.timestamp,
          );
        }
        if (expectedSearchResult.icon) {
          cy.icon(expectedSearchResult.icon);
        }
      },
    );
  }
}
