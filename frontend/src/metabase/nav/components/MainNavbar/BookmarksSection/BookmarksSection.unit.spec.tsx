import userEvent from "@testing-library/user-event";
import { times } from "underscore";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { setupStatefulBookmarksEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import type { Bookmark } from "metabase-types/api";
import {
  createMockBookmark,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { BookmarksSection } from "./BookmarksSection";

const TOKEN_FEATURES = createMockTokenFeatures({
  remote_sync: true,
  official_collections: true,
  audit_app: true,
});
mockSettings({ "token-features": TOKEN_FEATURES });
setupEnterprisePlugins();

function createEnterpriseState({
  isRemoteSyncEnabled,
}: {
  isRemoteSyncEnabled: boolean;
}) {
  return createMockState({
    settings: mockSettings({
      "token-features": TOKEN_FEATURES,
      "remote-sync-enabled": isRemoteSyncEnabled,
    }),
  });
}

type SetupOpts = {
  bookmarks: Bookmark[];
  hasEnterpriseFeatures?: boolean;
  isRemoteSyncEnabled?: boolean;
};

async function setup({
  bookmarks,
  hasEnterpriseFeatures = false,
  isRemoteSyncEnabled = false,
}: SetupOpts) {
  setupStatefulBookmarksEndpoints(bookmarks);

  renderWithProviders(<Route path="/" element={<BookmarksSection />} />, {
    storeInitialState: hasEnterpriseFeatures
      ? createEnterpriseState({ isRemoteSyncEnabled })
      : undefined,
    withRouter: true,
  });

  await screen.findByRole("section", { name: "Bookmarks" });
}

const createBookmarks = (howMany: number) => {
  return times(howMany, (i) => {
    const n = i + 1;
    return createMockBookmark({
      id: `bookmark-${n}`,
      name: `Bookmark ${n}`,
      item_id: n,
    });
  });
};

describe("BookmarkList", () => {
  it("shows drag handles when there are multiple bookmarks", async () => {
    const bookmarks = createBookmarks(3);

    await setup({ bookmarks });

    bookmarks.forEach((bookmark) => {
      expect(screen.getByText(bookmark.name)).toBeInTheDocument();
    });

    const grabberIcons = screen.getAllByLabelText("grabber icon");
    expect(grabberIcons).toHaveLength(bookmarks.length);
  });

  it("hides drag handles when there is only one bookmark", async () => {
    const bookmarks = createBookmarks(1);

    await setup({ bookmarks });

    bookmarks.forEach((bookmark) => {
      expect(screen.getByText(bookmark.name)).toBeInTheDocument();
    });

    expect(screen.queryByLabelText("grabber icon")).not.toBeInTheDocument();
  });

  it("renders the metric icon for metric bookmarks (#83340)", async () => {
    await setup({
      bookmarks: [
        createMockBookmark({
          id: "card-1",
          type: "card",
          card_type: "metric",
          display: "scalar",
          name: "Total revenue",
        }),
      ],
    });

    const bookmarkItem = screen.getByRole("listitem", {
      name: "Total revenue",
    });
    expect(
      within(bookmarkItem).getByLabelText("metric icon"),
    ).toBeInTheDocument();
  });

  it("renders a product analysis bookmark with its icon and a link to its page", async () => {
    await setup({
      bookmarks: [
        createMockBookmark({
          id: "card-7",
          type: "card",
          card_type: "product-analysis",
          item_id: 7,
          name: "Weekly habit",
        }),
      ],
    });

    const bookmarkItem = screen.getByRole("listitem", {
      name: "Weekly habit",
    });
    expect(
      within(bookmarkItem).getByLabelText("funnel icon"),
    ).toBeInTheDocument();
    expect(within(bookmarkItem).getByRole("link")).toHaveAttribute(
      "href",
      "/product-analysis/7-weekly-habit",
    );
  });

  describe("keyboard navigation (#85912)", () => {
    const LONG_NAME = "A bookmark with a name long enough to be truncated";

    it("only stops on each bookmark's link and remove button", async () => {
      await setup({ bookmarks: createBookmarks(2) });

      const [firstRemoveButton, secondRemoveButton] = screen.getAllByRole(
        "button",
        { name: "Remove bookmark" },
      );

      await userEvent.tab(); // the section header
      await userEvent.tab();
      expect(screen.getByRole("link", { name: /Bookmark 1/ })).toHaveFocus();
      await userEvent.tab();
      expect(firstRemoveButton).toHaveFocus();
      await userEvent.tab();
      expect(screen.getByRole("link", { name: /Bookmark 2/ })).toHaveFocus();
      await userEvent.tab();
      expect(secondRemoveButton).toHaveFocus();
    });

    it("shows the full name of a long bookmark when its link has focus", async () => {
      await setup({ bookmarks: [createMockBookmark({ name: LONG_NAME })] });

      await userEvent.tab(); // the section header
      await userEvent.tab();

      expect(await screen.findByRole("tooltip")).toHaveTextContent(LONG_NAME);
      expect(screen.getByRole("link")).not.toHaveAttribute("aria-describedby");
    });

    it("shows the remove button's tooltip when it has focus", async () => {
      await setup({ bookmarks: createBookmarks(1) });

      await userEvent.tab(); // the section header
      await userEvent.tab();
      await userEvent.tab();

      expect(
        screen.getByRole("button", { name: "Remove bookmark" }),
      ).toHaveFocus();
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Remove bookmark",
      );
    });

    it("moves focus to the next bookmark when one is removed with the keyboard", async () => {
      await setup({ bookmarks: createBookmarks(2) });

      await userEvent.tab(); // the section header
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.keyboard("{Enter}");

      const nextLink = screen.getByRole("link", { name: /Bookmark 2/ });
      expect(nextLink).toHaveFocus();

      await waitFor(() =>
        expect(
          screen.queryByRole("link", { name: /Bookmark 1/ }),
        ).not.toBeInTheDocument(),
      );

      expect(nextLink).toHaveFocus();
    });

    it("moves focus to the previous bookmark when the last one is removed with the keyboard", async () => {
      await setup({ bookmarks: createBookmarks(2) });

      await userEvent.tab(); // the section header
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.keyboard("{Enter}");

      expect(screen.getByRole("link", { name: /Bookmark 1/ })).toHaveFocus();
    });

    it("doesn't move focus to another bookmark when one is removed with the mouse", async () => {
      await setup({ bookmarks: createBookmarks(2) });

      await userEvent.click(
        screen.getAllByRole("button", { name: "Remove bookmark" })[0],
      );

      expect(
        screen.getByRole("link", { name: /Bookmark 2/ }),
      ).not.toHaveFocus();
    });
  });

  describe("collection bookmark icons (enterprise)", () => {
    it.each<{
      name: string;
      icon: string;
      overrides: Partial<Bookmark>;
      isRemoteSyncEnabled?: boolean;
    }>([
      {
        name: "Synced",
        icon: "synced_collection",
        overrides: { is_remote_synced: true },
        isRemoteSyncEnabled: true,
      },
      {
        name: "Official",
        icon: "official_collection",
        overrides: { authority_level: "official" },
      },
      {
        name: "Usage analytics",
        icon: "audit",
        overrides: { collection_type: "instance-analytics" },
      },
      { name: "Regular", icon: "folder", overrides: {} },
    ])(
      "renders the $icon icon for $name collection bookmarks",
      async ({ name, icon, overrides, isRemoteSyncEnabled }) => {
        await setup({
          bookmarks: [
            createMockBookmark({ type: "collection", name, ...overrides }),
          ],
          hasEnterpriseFeatures: true,
          isRemoteSyncEnabled,
        });

        const row = screen.getByRole("link", { name: new RegExp(name) });
        expect(within(row).getByLabelText(`${icon} icon`)).toBeInTheDocument();
      },
    );
  });
});
