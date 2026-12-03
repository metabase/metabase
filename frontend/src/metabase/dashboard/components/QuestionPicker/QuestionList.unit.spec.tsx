import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupSearchEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { DEFAULT_SEARCH_LIMIT } from "metabase/utils/constants";
import { createMockSearchResult } from "metabase-types/api/mocks";

import { QuestionList } from "./QuestionList";

describe("QuestionList", () => {
  it("starts a new search at the first page without requesting the previous page", async () => {
    setupSearchEndpoints([
      ...Array.from({ length: DEFAULT_SEARCH_LIMIT + 1 }, (_, index) =>
        createMockSearchResult({
          id: index + 1,
          name: `Orders ${index + 1}`,
          model: "card",
        }),
      ),
      createMockSearchResult({
        id: DEFAULT_SEARCH_LIMIT + 2,
        name: "Customers",
        model: "card",
      }),
    ]);
    const props = {
      collectionId: "root",
      hasCollections: true,
      showOnlyPublicCollections: false,
      onSelect: () => {},
    } as const;
    const { rerender } = renderWithProviders(
      <QuestionList {...props} searchText="Orders" />,
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Next page" }),
    );
    expect(
      await screen.findByText(`Orders ${DEFAULT_SEARCH_LIMIT + 1}`),
    ).toBeInTheDocument();

    rerender(<QuestionList {...props} searchText="Customers" />);
    expect(await screen.findByText("Customers")).toBeInTheDocument();
    const customerSearchOffsets = fetchMock.callHistory
      .calls("search")
      .map(({ url }) => new URL(url).searchParams)
      .filter((params) => params.get("q") === "Customers")
      .map((params) => params.get("offset"));
    expect(customerSearchOffsets).toEqual(["0"]);
  });
});
