import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { Segment } from "metabase-types/api";
import { createMockSegment } from "metabase-types/api/mocks";

import { SegmentItem } from ".";

type SetupOpts = {
  segment?: Partial<Segment>;
  href?: string;
  isDefault?: boolean;
};

function setup({
  segment: segmentOverrides,
  href = "/test",
  isDefault,
}: SetupOpts = {}) {
  const segment = createMockSegment(segmentOverrides);

  renderWithProviders(
    <Route
      path="/"
      element={
        <SegmentItem segment={segment} href={href} isDefault={isDefault} />
      }
    />,
    { withRouter: true },
  );
}

describe("SegmentItem", () => {
  it("should render segment with name, description, link, and list role", () => {
    const segmentUrl = Urls.dataModelSegment(1);
    setup({
      segment: {
        id: 1,
        name: "Premium Customers",
        definition_description: "Total > $1000",
      },
      href: segmentUrl,
    });

    expect(screen.getByText("Premium Customers")).toBeInTheDocument();
    expect(screen.getByText("Total > $1000")).toBeInTheDocument();

    const item = screen.getByRole("listitem");
    expect(item).toBeInTheDocument();
    expect(item).toHaveAttribute("href", segmentUrl);
    expect(item).toHaveAttribute("aria-label", "Premium Customers");
  });

  it("should not render definition description when empty", () => {
    setup({
      segment: {
        name: "Premium",
        definition_description: "",
      },
    });

    expect(
      screen.queryByTestId("list-item-description"),
    ).not.toBeInTheDocument();
  });

  it("should render Default badge when isDefault is true", () => {
    setup({
      segment: {
        name: "Premium Customers",
      },
      isDefault: true,
    });

    const item = screen.getByRole("listitem", {
      name: "Premium Customers, default segment",
    });
    expect(item).toHaveAttribute(
      "aria-label",
      "Premium Customers, default segment",
    );
    expect(within(item).getByText("Default")).toBeInTheDocument();
  });

  it.each([undefined, false])(
    "should not render Default badge when isDefault is %s",
    (isDefault) => {
      setup({
        segment: {
          name: "Premium Customers",
        },
        isDefault,
      });

      const item = screen.getByRole("listitem", { name: "Premium Customers" });
      expect(item).toHaveAttribute("aria-label", "Premium Customers");
      expect(screen.queryByText("Default")).not.toBeInTheDocument();
    },
  );
});
