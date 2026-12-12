import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";

import { DataActionsTabs } from "./DataActionsTabs";

describe("DataActionsTabs", () => {
  it.each([
    { tab: "Actions", href: "/data-studio/actions" },
    { tab: "Services", href: "/data-studio/services" },
    { tab: "Identity", href: "/data-studio/actions/identity" },
  ])(
    "selects the $tab tab at its URL with a trailing slash, and links it to $href",
    ({ tab, href }) => {
      renderWithProviders(<Route path="*" element={<DataActionsTabs />} />, {
        withRouter: true,
        initialRoute: `${href}/`,
      });

      expect(
        screen
          .getAllByRole("tab", { selected: true })
          .map((selected) => selected.getAttribute("aria-label")),
      ).toEqual([tab]);
      expect(screen.getByRole("tab", { name: tab })).toHaveAttribute(
        "href",
        href,
      );
    },
  );

  it("selects the Services tab on a service's secret", () => {
    renderWithProviders(<Route path="*" element={<DataActionsTabs />} />, {
      withRouter: true,
      initialRoute: "/data-studio/services/3/secrets/4",
    });

    expect(
      screen
        .getAllByRole("tab", { selected: true })
        .map((selected) => selected.getAttribute("aria-label")),
    ).toEqual(["Services"]);
  });
});
