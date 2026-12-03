import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { ExpandableString } from "./ExpandableString";

describe("ExpandableString", () => {
  it("expands and collapses with the keyboard without losing focus", async () => {
    render(<ExpandableString str="Strawberry and matcha" length={10} />);

    expect(screen.getByText("Strawbe...")).toBeInTheDocument();
    await userEvent.tab();
    expect(screen.getByText("View more")).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(screen.getByText("Strawberry and matcha")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "View less" })).toHaveFocus();

    await userEvent.keyboard(" ");
    expect(screen.getByText("Strawbe...")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "View more" })).toHaveFocus();
  });
});
