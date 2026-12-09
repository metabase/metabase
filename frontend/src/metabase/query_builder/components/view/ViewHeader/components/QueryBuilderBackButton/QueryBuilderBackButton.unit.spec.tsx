import userEvent from "@testing-library/user-event";

import {
  createMockQueryBuilderParentEntityState,
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";

import { QueryBuilderBackButton } from "./QueryBuilderBackButton";

const setup = () =>
  renderWithProviders(<QueryBuilderBackButton />, {
    withRouter: true,
    storeInitialState: createMockState({
      qb: createMockQueryBuilderState({
        parentEntity: createMockQueryBuilderParentEntityState({
          id: 1,
          model: "dashboard",
          name: "Test Dashboard",
        }),
      }),
    }),
  });

describe("QueryBuilderBackButton", () => {
  it("shows tooltip when hovered", async () => {
    setup();

    await userEvent.hover(
      screen.getByRole("link", { name: "Back to Test Dashboard" }),
    );

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Back to Test Dashboard",
    );
  });
});
