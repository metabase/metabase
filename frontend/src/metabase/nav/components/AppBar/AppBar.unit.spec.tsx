import userEvent from "@testing-library/user-event";

import {
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import {
  createMockMediaQueryList,
  renderWithProviders,
  screen,
} from "__support__/ui";
import {
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { AppBar, type AppBarProps } from "./AppBar";

describe("AppBar", () => {
  let matchMediaSpy: jest.SpyInstance;

  beforeEach(() => {
    setupUserMetabotPermissionsEndpoint();
    setupDatabasesEndpoints([]);
    setupRecentViewsAndSelectionsEndpoints([]);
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

    it("should render the desktop app bar", () => {
      const props = getProps({
        isNavBarEnabled: true,
        isCollectionPathVisible: true,
        isSearchVisible: true,
        isNewButtonVisible: true,
        isLogoVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByTestId("main-logo")).toBeInTheDocument();
      expect(screen.getByTestId("sidebar-toggle")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Search" }),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "New" })).toBeInTheDocument();
    });

    it("should open the navbar when the logo is clicked", async () => {
      const props = getProps({
        isNavBarEnabled: true,
        isNavBarOpen: false,
        isLogoVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });
      await userEvent.click(screen.getByTestId("main-logo-link"));

      expect(props.onOpenNavbar).toHaveBeenCalledTimes(1);
    });

    it("should render the desktop app bar for saved questions and dashboards", () => {
      const props = getProps({
        isCollectionPathVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByTestId("collection-path")).toBeInTheDocument();
      expect(screen.queryByTestId("question-lineage")).not.toBeInTheDocument();
    });

    it("should render the desktop app bar for unsaved questions", () => {
      const props = getProps({
        isCollectionPathVisible: true,
        isQuestionLineageVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByTestId("question-lineage")).toBeInTheDocument();
      expect(screen.queryByTestId("collection-path")).not.toBeInTheDocument();
    });

    it("should render the search bar when embedded", () => {
      const props = getProps({
        isNavBarEnabled: true,
        isCollectionPathVisible: true,
        isSearchVisible: true,
        isEmbeddingIframe: true,
        isNewButtonVisible: true,
        isLogoVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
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

    it("should render the mobile app bar", () => {
      const props = getProps({
        isNavBarEnabled: true,
        isCollectionPathVisible: true,
        isSearchVisible: true,
        isNewButtonVisible: true,
        isLogoVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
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

    it("should render the mobile app bar for saved questions and dashboards", () => {
      const props = getProps({
        isCollectionPathVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByTestId("collection-path")).toBeInTheDocument();
      expect(screen.queryByTestId("question-lineage")).not.toBeInTheDocument();
    });

    it("should render the mobile app bar for unsaved questions", () => {
      const props = getProps({
        isCollectionPathVisible: true,
        isQuestionLineageVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByTestId("question-lineage")).toBeInTheDocument();
      expect(screen.queryByTestId("collection-path")).not.toBeInTheDocument();
    });

    it("should render the search bar when embedded", () => {
      const props = getProps({
        isNavBarEnabled: true,
        isCollectionPathVisible: true,
        isSearchVisible: true,
        isEmbeddingIframe: true,
        isNewButtonVisible: true,
        isLogoVisible: true,
      });

      renderWithProviders(<AppBar {...props} />, {
        withRouter: true,
        withKBar: true,
      });

      expect(screen.getByPlaceholderText("Search…")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Search" }),
      ).not.toBeInTheDocument();
    });
  });
});

const getProps = (opts?: Partial<AppBarProps>): AppBarProps => ({
  detailView: null,
  currentUser: createMockUser({
    permissions: createMockUserPermissions({ can_create_queries: true }),
  }),
  collectionBreadcrumbs: (
    <span data-testid="collection-path">Collection breadcrumb</span>
  ),
  questionLineage: <span data-testid="question-lineage">Question lineage</span>,
  onToggleNavbar: jest.fn<void, []>(),
  onOpenNavbar: jest.fn<void, []>(),
  onCloseNavbar: jest.fn<void, []>(),
  ...opts,
});
