import { renderWithProviders, screen } from "__support__/ui";

import { SearchResultSection } from "./SearchResultSection";

describe("SearchResultSection", () => {
  it("should show the number of results", () => {
    renderWithProviders(<SearchResultSection results={[]} totalResults={42} />);

    expect(screen.getByText("42 results")).toBeInTheDocument();
  });

  it("should mark the number as a lower bound when the search reached its cap", () => {
    renderWithProviders(
      <SearchResultSection results={[]} totalResults={1000} isTotalCapped />,
    );

    expect(screen.getByText("1000+ results")).toBeInTheDocument();
  });
});
