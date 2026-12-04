import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";
import { times } from "underscore";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { setupDeleteBookmarkEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { Bookmark } from "metabase-types/api";
import {
  createMockBookmark,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import BookmarkList from "./BookmarkList";

const mockProps: ComponentProps<typeof BookmarkList> = {
  bookmarks: [],
  onSelect: jest.fn(),
  reorderBookmarks: jest.fn(),
  onToggle: jest.fn(),
  initialState: "expanded",
};

const enterpriseState = createMockState({
  settings: mockSettings({
    "token-features": createMockTokenFeatures({
      remote_sync: true,
      official_collections: true,
      audit_app: true,
    }),
  }),
});
setupEnterprisePlugins();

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
  it("shows drag handles when there are multiple bookmarks", () => {
    const bookmarks = createBookmarks(3);

    renderWithProviders(<BookmarkList {...mockProps} bookmarks={bookmarks} />);

    bookmarks.forEach((bookmark) => {
      expect(screen.getByText(bookmark.name)).toBeInTheDocument();
    });

    const grabberIcons = screen.getAllByLabelText("grabber icon");
    expect(grabberIcons).toHaveLength(bookmarks.length);
  });

  it("hides drag handles when there is only one bookmark", () => {
    const bookmarks = createBookmarks(1);

    renderWithProviders(<BookmarkList {...mockProps} bookmarks={bookmarks} />);

    bookmarks.forEach((bookmark) => {
      expect(screen.getByText(bookmark.name)).toBeInTheDocument();
    });

    expect(screen.queryByLabelText("grabber icon")).not.toBeInTheDocument();
  });

  it("renders the metric icon for metric bookmarks (#83340)", () => {
    renderWithProviders(
      <BookmarkList
        {...mockProps}
        bookmarks={[
          createMockBookmark({
            id: "card-1",
            type: "card",
            card_type: "metric",
            display: "scalar",
            name: "Total revenue",
          }),
        ]}
      />,
    );

    const bookmarkItem = screen.getByRole("listitem", {
      name: "Total revenue",
    });
    expect(
      within(bookmarkItem).getByLabelText("metric icon"),
    ).toBeInTheDocument();
  });

  describe("keyboard navigation (#85912)", () => {
    const LONG_NAME = "A bookmark with a name long enough to be truncated";

    it("only stops on each bookmark's link and remove button", async () => {
      renderWithProviders(
        <BookmarkList {...mockProps} bookmarks={createBookmarks(2)} />,
      );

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
      renderWithProviders(
        <BookmarkList
          {...mockProps}
          bookmarks={[createMockBookmark({ name: LONG_NAME })]}
        />,
      );

      await userEvent.tab(); // the section header
      await userEvent.tab();

      expect(await screen.findByRole("tooltip")).toHaveTextContent(LONG_NAME);
      expect(screen.getByRole("link")).not.toHaveAttribute("aria-describedby");
    });

    it("shows the remove button's tooltip when it has focus", async () => {
      renderWithProviders(
        <BookmarkList {...mockProps} bookmarks={createBookmarks(1)} />,
      );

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
      const bookmarks = createBookmarks(2);
      setupDeleteBookmarkEndpoint(bookmarks[0]);
      const { rerender } = renderWithProviders(
        <BookmarkList {...mockProps} bookmarks={bookmarks} />,
      );

      await userEvent.tab(); // the section header
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.keyboard("{Enter}");

      const nextLink = screen.getByRole("link", { name: /Bookmark 2/ });
      expect(nextLink).toHaveFocus();

      rerender(<BookmarkList {...mockProps} bookmarks={[bookmarks[1]]} />);

      expect(nextLink).toHaveFocus();
    });

    it("moves focus to the previous bookmark when the last one is removed with the keyboard", async () => {
      const bookmarks = createBookmarks(2);
      setupDeleteBookmarkEndpoint(bookmarks[1]);
      renderWithProviders(
        <BookmarkList {...mockProps} bookmarks={bookmarks} />,
      );

      await userEvent.tab(); // the section header
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.tab();
      await userEvent.keyboard("{Enter}");

      expect(screen.getByRole("link", { name: /Bookmark 1/ })).toHaveFocus();
    });

    it("doesn't move focus to another bookmark when one is removed with the mouse", async () => {
      const bookmarks = createBookmarks(2);
      setupDeleteBookmarkEndpoint(bookmarks[0]);
      renderWithProviders(
        <BookmarkList {...mockProps} bookmarks={bookmarks} />,
      );

      await userEvent.click(
        screen.getAllByRole("button", { name: "Remove bookmark" })[0],
      );

      expect(
        screen.getByRole("link", { name: /Bookmark 2/ }),
      ).not.toHaveFocus();
    });
  });

  describe("collection bookmark icons (enterprise)", () => {
    it.each<{ name: string; icon: string; overrides: Partial<Bookmark> }>([
      {
        name: "Synced",
        icon: "synced_collection",
        overrides: { is_remote_synced: true },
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
      ({ name, icon, overrides }) => {
        renderWithProviders(
          <BookmarkList
            {...mockProps}
            bookmarks={[
              createMockBookmark({ type: "collection", name, ...overrides }),
            ]}
          />,
          { storeInitialState: enterpriseState },
        );

        const row = screen.getByRole("link", { name: new RegExp(name) });
        expect(within(row).getByLabelText(`${icon} icon`)).toBeInTheDocument();
      },
    );
  });
});
