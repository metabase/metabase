import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { SidebarLink } from "./SidebarLink";

type SetupOpts = {
  url?: string;
  name?: string;
};

function setup({ url, name = "Reports" }: SetupOpts = {}) {
  const onClick = jest.fn<void, []>();
  renderWithProviders(
    <SidebarLink url={url} icon="folder" onClick={onClick}>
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
});
