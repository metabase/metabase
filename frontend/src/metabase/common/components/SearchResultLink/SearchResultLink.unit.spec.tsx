import { setupBasename } from "__support__/basename";
import { renderWithProviders, screen } from "__support__/ui";

import { SearchResultLink } from "./SearchResultLink";

type SetupOpts = {
  href: string;
};

function setup({ href }: SetupOpts) {
  renderWithProviders(<SearchResultLink href={href}>Sample</SearchResultLink>);
}

describe("SearchResultLink", () => {
  it("links to the path", () => {
    setup({ href: "/browse/databases/1-sample" });
    expect(screen.getByRole("link", { name: "Sample" })).toHaveAttribute(
      "href",
      "/browse/databases/1-sample",
    );
  });

  describe("under a subpath", () => {
    setupBasename("/metabase");

    it("keeps the subpath in the link", () => {
      setup({ href: "/browse/databases/1-sample" });
      expect(screen.getByRole("link", { name: "Sample" })).toHaveAttribute(
        "href",
        "/metabase/browse/databases/1-sample",
      );
    });
  });
});
