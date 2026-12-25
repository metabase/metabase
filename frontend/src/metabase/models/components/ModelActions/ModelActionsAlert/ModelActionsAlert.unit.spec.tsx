import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import * as Analytics from "metabase/analytics";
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
  it("links Data Studio to the migration page for admins", () => {
    setup();

    expect(
      screen.getByText(/Use data actions instead of model actions/),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        /An admin can convert your model actions to data actions in/,
      ),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Data Studio" })).toHaveAttribute(
      "href",
      "/data-studio/actions/tools/migrate-model-actions",
    );
  });

  it("tracks a click on the Data Studio link", async () => {
    const trackSimpleEvent = jest.spyOn(Analytics, "trackSimpleEvent");
    setup();

    await userEvent.click(screen.getByRole("link", { name: "Data Studio" }));

    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "model_actions_migration_link_clicked",
      triggered_from: "model_actions_alert",
    });
    trackSimpleEvent.mockRestore();
  });

  it("tells other users that an admin can move the actions, without a link", () => {
    setup({ isAdmin: false });

    expect(
      screen.getByText(
        "An admin can convert your model actions to data actions in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("tells admins in an iframe that an admin can move the actions, without a link", () => {
    setup({ isEmbedded: true });

    expect(
      screen.getByText(
        "An admin can convert your model actions to data actions in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
