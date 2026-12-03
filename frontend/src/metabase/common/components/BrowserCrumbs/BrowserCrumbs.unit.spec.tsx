import { useState } from "react";

import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";

import { BrowserCrumbs } from "./BrowserCrumbs";

it("keeps focus on the same destination when a parent crumb is inserted", () => {
  function Trail() {
    const [showParent, setShowParent] = useState(false);
    const crumbs = [
      ...(showParent
        ? [{ title: "Our analytics", to: "/collection/root" }]
        : []),
      { title: "Reports", to: "/collection/2-reports" },
      { title: "Revenue" },
    ];
    return (
      <>
        <button onClick={() => setShowParent(true)}>Load parent</button>
        <BrowserCrumbs crumbs={crumbs} />
      </>
    );
  }
  renderWithProviders(<Route path="/" element={<Trail />} />, {
    withRouter: true,
  });
  screen.getByRole("link", { name: "Reports" }).focus();
  fireEvent.click(screen.getByRole("button", { name: "Load parent" }));

  expect(screen.getByRole("link", { name: "Our analytics" })).toBeVisible();
  expect(screen.getByRole("link", { name: "Reports" })).toHaveFocus();
});
