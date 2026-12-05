import userEvent from "@testing-library/user-event";

import { screen, within } from "__support__/ui";
import type { URLSearchFilterQueryParams } from "metabase/common/search/types";
import { reinitialize } from "metabase/plugins";
import type { SearchSidebarSetupOptions } from "metabase/search/components/SearchSidebar/tests/setup";
import { setup } from "metabase/search/components/SearchSidebar/tests/setup";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

beforeEach(reinitialize);

const setupPremium = async (opts?: SearchSidebarSetupOptions) => {
  setup({
    ...opts,
    tokenFeatures: createMockTokenFeatures({ content_verification: true }),
    enterprisePlugins: ["content_verification"],
  });
};

describe("SearchFilterSidebar", () => {
  it("renders `Curated` filter", async () => {
    await setupPremium();

    expect(screen.getByTestId("curated-search-filter")).toBeInTheDocument();
  });

  it("should turn on the `Curated` filter", async () => {
    const onChange = jest.fn<void, [URLSearchFilterQueryParams]>();
    await setupPremium({ value: { search_native_query: "true" }, onChange });

    const toggle = within(
      screen.getByTestId("curated-search-filter"),
    ).getByRole("switch");
    expect(toggle).not.toBeChecked();

    await userEvent.click(toggle);

    expect(onChange).toHaveBeenCalledWith({
      search_native_query: "true",
      curated: "true",
    });
  });

  it("should hydrate the `Curated` filter from the URL and turn it off", async () => {
    const onChange = jest.fn<void, [URLSearchFilterQueryParams]>();
    await setupPremium({
      value: { search_native_query: "true", curated: "true" },
      onChange,
    });

    const toggle = within(
      screen.getByTestId("curated-search-filter"),
    ).getByRole("switch");
    expect(toggle).toBeChecked();

    await userEvent.click(toggle);

    expect(onChange).toHaveBeenCalledWith({ search_native_query: "true" });
  });
});

it.each(["official_collections", "library"] as const)(
  "shows curated search with %s alone",
  (feature) => {
    setup({
      tokenFeatures: createMockTokenFeatures({ [feature]: true }),
      enterprisePlugins: ["content_verification"],
    });
    expect(screen.getByText("Curated content only")).toBeInTheDocument();
  },
);
