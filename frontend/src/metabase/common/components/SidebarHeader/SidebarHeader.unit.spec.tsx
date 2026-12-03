import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { SidebarHeader } from "./SidebarHeader";

describe("SidebarHeader", () => {
  it("allows keyboard users to go back and close the sidebar", async () => {
    const onBack = jest.fn<void, []>();
    const onClose = jest.fn<void, []>();
    render(
      <SidebarHeader
        title="Archived snippets"
        onBack={onBack}
        onClose={onClose}
      />,
    );

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Archived snippets" }),
    ).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onBack).toHaveBeenCalledTimes(1);

    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Close" })).toHaveFocus();
    await userEvent.keyboard(" ");
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
