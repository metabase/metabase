import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { Icon } from "metabase/ui";

import { NavbarPromoCard } from "./NavbarPromoCard";

type SetupOpts = {
  href?: string;
  external?: boolean;
};

function setup({ href, external = false }: SetupOpts = {}) {
  const onDismiss = jest.fn<void, []>();
  renderWithProviders(
    href !== undefined ? (
      <NavbarPromoCard
        icon={<Icon name="info" />}
        title="News"
        linkText="Learn more"
        linkHref={href}
        external={external}
        onDismiss={onDismiss}
      />
    ) : (
      <NavbarPromoCard
        icon={<Icon name="info" />}
        title="News"
        linkText="Learn more"
        linkTo="/browse/databases"
        onDismiss={onDismiss}
      />
    ),
    { withRouter: true },
  );
  return { onDismiss };
}

describe("NavbarPromoCard", () => {
  it("renders internal navigation", () => {
    setup();
    expect(screen.getByRole("link", { name: "Learn more" })).toHaveAttribute(
      "href",
      "/browse/databases",
    );
  });

  it("opens external destinations in a new tab", () => {
    setup({ href: "https://example.com/news", external: true });
    expect(screen.getByRole("link", { name: "Learn more" })).toHaveAttribute(
      "target",
      "_blank",
    );
    expect(screen.getByRole("link", { name: "Learn more" })).toHaveAttribute(
      "rel",
      "noreferrer",
    );
  });

  it("dismisses the card", async () => {
    const { onDismiss } = setup();
    await userEvent.click(
      screen.getByRole("button", { name: "Dismiss notification" }),
    );
    expect(onDismiss).toHaveBeenCalledTimes(1);
  });
});
