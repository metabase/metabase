import { screen } from "__support__/ui";

import type { SearchSidebarSetupOptions } from "./setup";
import { setup } from "./setup";

const setupEnterprise = async (opts?: SearchSidebarSetupOptions) => {
  setup({
    ...opts,
    enterprisePlugins: ["content_verification"],
  });
};

describe("SearchFilterSidebar", () => {
  it("should not render `Curated` filter when neither content_verification nor remote_sync plugin is enabled", async () => {
    await setupEnterprise();

    expect(
      screen.queryByTestId("curated-search-filter"),
    ).not.toBeInTheDocument();
  });
});
