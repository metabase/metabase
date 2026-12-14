import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";

import {
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  createMockMediaQueryList,
  renderWithProviders,
  screen,
} from "__support__/ui";
import type { Settings, User } from "metabase-types/api";
import { createMockSettings, createMockUser } from "metabase-types/api/mocks";

import { AppBar } from "./AppBar";

type AppBarProps = ComponentProps<typeof AppBar>;

type SetupOpts = {
  props?: Partial<AppBarProps>;
  user?: User;
  settings?: Settings;
};

async function setup({
  props: overrides,
  user = createMockUser(),
  settings = createMockSettings(),
}: SetupOpts = {}) {
  setupUserMetabotPermissionsEndpoint();
  setupDatabasesEndpoints([]);
  setupRecentViewsAndSelectionsEndpoints([]);
  const props: AppBarProps = {
    detailView: null,
    collectionBreadcrumbs: (
      <span data-testid="collection-path">Collection breadcrumb</span>
    ),
    questionLineage: (
      <span data-testid="question-lineage">Question lineage</span>
    ),
    onToggleNavbar: jest.fn<void, []>(),
    onOpenNavbar: jest.fn<void, []>(),
    onCloseNavbar: jest.fn<void, []>(),
    ...overrides,
  };
  renderWithProviders(<AppBar {...props} />, {
    withRouter: true,
    withKBar: true,
    storeInitialState: createMockState({
      currentUser: user,
      settings: mockSettings(settings),
    }),
  });
  await act(() => fetchMock.callHistory.flush(true));
  return { props };
}

describe("AppBar", () => {
  let matchMediaSpy: jest.SpyInstance<
    ReturnType<typeof window.matchMedia>,
    Parameters<typeof window.matchMedia>
  >;

  beforeEach(() => {
    matchMediaSpy = jest.spyOn(window, "matchMedia");
  });

  afterEach(() => {
    matchMediaSpy.mockRestore();
  });

  describe("large screens", () => {
    beforeEach(() => {
      matchMediaSpy.mockReturnValue(
        createMockMediaQueryList({ matches: false }),
      );
    });

    it("renders the desktop app bar", async () => {
      await setup({
        props: {
          isNavBarEnabled: true,
          isCollectionPathVisible: true,
          isSearchVisible: true,
          isNewButtonVisible: true,
          isLogoVisible: true,
        },
      });

      expect(screen.getByTestId("main-logo")).toBeInTheDocument();
      expect(screen.getByTestId("sidebar-toggle")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Search" }),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "New" })).toBeInTheDocument();
    });

    it("opens the navbar when the logo is clicked", async () => {
      const { props } = await setup({
        props: {
          isNavBarEnabled: true,
          isNavBarOpen: false,
          isLogoVisible: true,
        },
      });
      await userEvent.click(screen.getByTestId("main-logo-link"));

      expect(props.onOpenNavbar).toHaveBeenCalledTimes(1);
    });

    it("renders the desktop app bar for saved questions and dashboards", async () => {
      await setup({
        props: {
          isCollectionPathVisible: true,
        },
      });

      expect(screen.getByTestId("collection-path")).toBeInTheDocument();
      expect(screen.queryByTestId("question-lineage")).not.toBeInTheDocument();
    });

    it("renders the desktop app bar for unsaved questions", async () => {
      await setup({
        props: {
          isCollectionPathVisible: true,
          isQuestionLineageVisible: true,
        },
      });

      expect(screen.getByTestId("question-lineage")).toBeInTheDocument();
      expect(screen.queryByTestId("collection-path")).not.toBeInTheDocument();
    });

    it("renders the search bar when embedded", async () => {
      await setup({
        props: {
          isNavBarEnabled: true,
          isCollectionPathVisible: true,
          isSearchVisible: true,
          isEmbeddingIframe: true,
          isNewButtonVisible: true,
          isLogoVisible: true,
        },
      });

      expect(screen.getByPlaceholderText("Search…")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Search" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("small screens", () => {
    beforeEach(() => {
      matchMediaSpy.mockReturnValue(
        createMockMediaQueryList({ matches: true }),
      );
    });

    it("closes the sidebar when embedded search becomes active", async () => {
      const { props } = await setup({
        props: {
          isNavBarEnabled: true,
          isNavBarOpen: true,
          isSearchVisible: true,
          isEmbeddingIframe: true,
          isLogoVisible: true,
        },
      });
      await userEvent.click(screen.getByPlaceholderText("Search…"));
      expect(props.onCloseNavbar).toHaveBeenCalledTimes(1);
    });

    it("renders the mobile app bar", async () => {
      await setup({
        props: {
          isNavBarEnabled: true,
          isCollectionPathVisible: true,
          isSearchVisible: true,
          isNewButtonVisible: true,
          isLogoVisible: true,
        },
      });

      expect(screen.getByTestId("main-logo")).toBeInTheDocument();
      expect(screen.getByTestId("sidebar-toggle")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Search" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "New" }),
      ).not.toBeInTheDocument();
    });

    it("renders the mobile app bar for saved questions and dashboards", async () => {
      await setup({
        props: {
          isCollectionPathVisible: true,
        },
      });

      expect(screen.getByTestId("collection-path")).toBeInTheDocument();
      expect(screen.queryByTestId("question-lineage")).not.toBeInTheDocument();
    });

    it("renders the mobile app bar for unsaved questions", async () => {
      await setup({
        props: {
          isCollectionPathVisible: true,
          isQuestionLineageVisible: true,
        },
      });

      expect(screen.getByTestId("question-lineage")).toBeInTheDocument();
      expect(screen.queryByTestId("collection-path")).not.toBeInTheDocument();
    });

    it("renders the search bar when embedded", async () => {
      await setup({
        props: {
          isNavBarEnabled: true,
          isCollectionPathVisible: true,
          isSearchVisible: true,
          isEmbeddingIframe: true,
          isNewButtonVisible: true,
          isLogoVisible: true,
        },
      });

      expect(screen.getByPlaceholderText("Search…")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Search" }),
      ).not.toBeInTheDocument();
    });
  });
});
