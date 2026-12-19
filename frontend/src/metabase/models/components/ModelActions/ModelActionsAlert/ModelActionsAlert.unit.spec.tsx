import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type * as IframeUtils from "metabase/utils/iframe";
import { isWithinIframe } from "metabase/utils/iframe";
import { createMockUser } from "metabase-types/api/mocks";

import { ModelActionsAlert } from "./ModelActionsAlert";

jest.mock("metabase/utils/iframe", () => ({
  ...jest.requireActual<typeof IframeUtils>("metabase/utils/iframe"),
  isWithinIframe: jest.fn(() => false),
}));

type SetupOpts = {
  isAdmin?: boolean;
  isEmbedded?: boolean;
};

function setup({ isAdmin = true, isEmbedded = false }: SetupOpts = {}) {
  jest.mocked(isWithinIframe).mockReturnValue(isEmbedded);
  renderWithProviders(<ModelActionsAlert />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: isAdmin }),
    }),
  });
}

describe("ModelActionsAlert", () => {
  it("links admins to the migration page", () => {
    setup();

    expect(
      screen.getByText(/Model actions won't be supported/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", {
        name: "Move your model actions to data actions",
      }),
    ).toHaveAttribute(
      "href",
      "/data-studio/actions/tools/migrate-model-actions",
    );
    expect(screen.queryByText(/An admin can/)).not.toBeInTheDocument();
  });

  it("tells other users that an admin can move the actions", () => {
    setup({ isAdmin: false });

    expect(
      screen.getByText(
        "An admin can move your model actions to data actions in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("only shows the notice in an iframe", () => {
    setup({ isEmbedded: true });

    expect(
      screen.getByText(/Model actions won't be supported/),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.queryByText(/An admin can/)).not.toBeInTheDocument();
  });
});
