import fetchMock from "fetch-mock";

import { setupCollectionsEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { delay } from "__support__/utils";
import { createMockCollection } from "metabase-types/api/mocks";

import { OfficialCollectionsWarning } from "./OfficialCollectionsWarning";

describe("OfficialCollectionsWarning", () => {
  it("skips collection list request without official collections feature", async () => {
    setupCollectionsEndpoints({
      collections: [
        createMockCollection({
          id: 1,
          name: "Sales",
          authority_level: "official",
        }),
      ],
    });
    renderWithProviders(<OfficialCollectionsWarning />);

    await delay(0);
    await fetchMock.callHistory.flush(true);
    expect(fetchMock.callHistory.called("collection-list")).toBe(false);
    expect(
      screen.queryByText(
        "Official collections and verification are hidden with git integration",
      ),
    ).not.toBeInTheDocument();
  });
});
