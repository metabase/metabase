import { renderWithProviders, screen } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import { createRequiredFilterFixture } from "../../test-utils";

import { RequiredFilterEmptyState } from "./RequiredFilterEmptyState";

describe("RequiredFilterEmptyState", () => {
  it("renders the title, message naming the table and field, and optional action", () => {
    const { tableQuery } = createRequiredFilterFixture({
      required_filter_default: null,
    });
    const violation = checkNotNull(Lib.requiredFilterViolation(tableQuery));

    renderWithProviders(
      <RequiredFilterEmptyState
        query={tableQuery}
        violation={violation}
        action={<a href="/question">Open in query builder</a>}
      />,
    );

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Queries on Orders need a filter on Created At, and it has no default value.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Open in query builder" }),
    ).toHaveAttribute("href", "/question");
  });
});
