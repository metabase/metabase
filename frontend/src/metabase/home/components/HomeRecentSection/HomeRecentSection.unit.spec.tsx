import { setupRecentViewsEndpoints } from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { activityApi } from "metabase/api";
import { dayjs } from "metabase/dayjs";
import type { User } from "metabase-types/api";
import {
  createMockRecentTableItem,
  createMockUser,
} from "metabase-types/api/mocks";

import { HomeRecentSection } from "./HomeRecentSection";

interface SetupOpts {
  user?: User;
}

const setup = async ({ user = createMockUser() }: SetupOpts = {}) => {
  setupRecentViewsEndpoints([
    createMockRecentTableItem({
      model: "table",
      name: "ORDERS",
      display_name: "Orders",
    }),
  ]);

  const view = renderWithProviders(<HomeRecentSection />, {
    storeInitialState: {
      currentUser: user,
    },
  });

  await waitForLoaderToBeRemoved();
  return view;
};

describe("HomeRecentSection", () => {
  describe("new installers", () => {
    it("should show a help link for new installers", async () => {
      await setup({
        user: createMockUser({
          is_installer: true,
          first_login: dayjs().add(1, "hour").toISOString(),
        }),
      });

      expect(screen.getByText("Metabase tips")).toBeInTheDocument();
    });

    it("should not show a help link for regular users", async () => {
      await setup({
        user: createMockUser({
          is_installer: false,
          first_login: dayjs().subtract(1, "year").toISOString(),
        }),
      });

      expect(screen.queryByText("Metabase tips")).not.toBeInTheDocument();
    });
  });

  it("keeps focus on the same item when a newer item comes in", async () => {
    const { store } = await setup();
    const orders = screen.getByRole("link", { name: /Orders/ });
    orders.focus();

    await act(async () => {
      await store.dispatch(
        activityApi.util.upsertQueryData("listRecents", undefined, [
          createMockRecentTableItem({ id: 2, display_name: "People" }),
          createMockRecentTableItem({ id: 1, display_name: "Orders" }),
        ]),
      );
    });

    expect(
      await screen.findByRole("link", { name: /People/ }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /Orders/ })).toHaveFocus();
  });

  it("should render a list of recent items", async () => {
    await setup();

    expect(screen.getByText("Pick up where you left off")).toBeInTheDocument();
    expect(screen.getByText("Orders")).toBeInTheDocument();
  });
});
