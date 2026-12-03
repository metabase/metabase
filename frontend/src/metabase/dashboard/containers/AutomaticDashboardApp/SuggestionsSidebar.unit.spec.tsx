import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { RelatedDashboardXRays } from "metabase-types/api";

import { SuggestionsSidebar } from "./SuggestionsSidebar";

describe("SuggestionsSidebar", () => {
  it("keeps focus on the same suggestion when an earlier group disappears", async () => {
    const zoomIn = [
      {
        title: "Orders by category",
        url: "/auto/dashboard/1",
        description: "",
      },
    ];
    const related = [
      { title: "Revenue", url: "/auto/dashboard/2", description: "" },
    ];
    function Dashboard() {
      const [groups, setGroups] = useState<RelatedDashboardXRays>({
        "zoom-in": zoomIn,
        related,
      });
      return (
        <>
          <SuggestionsSidebar related={groups} />
          <button onClick={() => setGroups({ related })}>
            Refresh suggestions
          </button>
        </>
      );
    }
    renderWithProviders(<Route path="/" element={<Dashboard />} />, {
      withRouter: true,
      initialRoute: "/",
    });

    await userEvent.tab();
    await userEvent.tab();
    expect(screen.getByRole("link", { name: /Revenue/ })).toHaveFocus();

    fireEvent.click(
      screen.getByRole("button", { name: "Refresh suggestions" }),
    );
    expect(
      screen.queryByRole("link", { name: /Orders by category/ }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: /Revenue/ })).toHaveFocus();
  });
});
