import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  act,
  fireEvent,
  render,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { Route } from "metabase/router";

import { Breadcrumbs, type Crumb } from "./Breadcrumbs";

describe("Breadcrumbs", () => {
  it("keeps focus on the same destination when a parent crumb appears", () => {
    function Trail() {
      const [showParent, setShowParent] = useState(false);
      const crumbs: Crumb[] = [["Reports", "/collection/2-reports"], "Revenue"];
      if (showParent) {
        crumbs.unshift(["Our analytics", "/collection/root"]);
      }
      return (
        <>
          <button onClick={() => setShowParent(true)}>Load parent</button>
          <Breadcrumbs crumbs={crumbs} />
        </>
      );
    }
    renderWithProviders(<Route path="/" element={<Trail />} />, {
      withRouter: true,
    });
    const link = screen.getByRole("link", { name: "Reports" });
    act(() => link.focus());
    fireEvent.click(screen.getByRole("button", { name: "Load parent" }));

    expect(screen.getByRole("link", { name: "Our analytics" })).toBeVisible();
    expect(screen.getByRole("link", { name: "Reports" })).toHaveFocus();
  });

  it("allows a keyboard user to activate an action crumb", async () => {
    const onClick = jest.fn<void, []>();
    render(
      <Breadcrumbs
        crumbs={[["Parent collection", onClick], "Current collection"]}
      />,
    );

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Parent collection" }),
    ).toHaveFocus();
    await userEvent.keyboard(" ");
    expect(onClick).toHaveBeenCalledTimes(1);
  });
});
