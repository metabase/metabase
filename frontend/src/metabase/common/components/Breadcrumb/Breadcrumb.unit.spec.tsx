import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { Breadcrumb } from "./Breadcrumb";

describe("Breadcrumb", () => {
  it("allows a keyboard user to activate an action crumb", async () => {
    const onClick = jest.fn<void, []>();
    render(<Breadcrumb onClick={onClick}>Choose a collection</Breadcrumb>);

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Choose a collection" }),
    ).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onClick).toHaveBeenCalledTimes(1);
  });
});
