import userEvent from "@testing-library/user-event";

import { getIcon, renderWithProviders, screen } from "__support__/ui";
import type { IconData } from "metabase/common/utils/icon";
import type { IconName } from "metabase-types/api";

import { SidebarLink } from "./SidebarLink";

type SetupOpts = {
  url?: string;
  icon?: IconName | IconData;
  name?: string;
};

function setup({ url, icon = "folder", name = "Reports" }: SetupOpts = {}) {
  const onClick = jest.fn<void, []>();
  renderWithProviders(
    <SidebarLink url={url} icon={icon} onClick={onClick}>
      {name}
    </SidebarLink>,
    { withRouter: true },
  );
  return { onClick };
}

describe("SidebarLink", () => {
  it("renders a link when a destination is supplied", () => {
    setup({ url: "/collection/1" });
    expect(screen.getByRole("link", { name: "Reports" })).toHaveAttribute(
      "href",
      "/collection/1",
    );
  });

  it("renders a keyboard-accessible action without a destination", async () => {
    const { onClick } = setup();
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Reports" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it("shows long names in a tooltip on focus", async () => {
    const name = "A collection with a name long enough to be truncated";
    setup({ url: "/collection/1", name });
    await userEvent.tab();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(name);
  });

  it("shows the icon tooltip on hover", async () => {
    setup({
      url: "/collection/1",
      icon: { name: "official_collection", tooltip: "Official collection" },
    });
    await userEvent.hover(getIcon("official_collection"));
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Official collection",
    );
  });
});
