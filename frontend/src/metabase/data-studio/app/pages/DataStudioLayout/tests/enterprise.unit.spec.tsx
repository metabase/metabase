import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupListTestFixturesEndpoint,
  setupListTestSuitesEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { PLUGIN_DATA_TESTING, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockTestFixture,
  createMockTestSuite,
} from "metabase-types/api/mocks";

import { DEFAULT_EE_SETTINGS, setup } from "./setup";

describe("DataStudioLayout", () => {
  beforeEach(() => {
    fetchMock.removeRoutes();
    fetchMock.clearHistory();
    jest.clearAllMocks();
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("remote sync", () => {
    afterEach(() => {
      reinitialize();
    });

    it("offers remote sync setup in modal", async () => {
      setup(DEFAULT_EE_SETTINGS);

      await userEvent.click(
        await screen.findByRole("button", { name: "Set up git integration" }),
      );

      expect(
        await screen.findByText("Set up git integration for your Library"),
      ).toBeInTheDocument();
    });

    it("shows remote sync controls once set up", async () => {
      setup({ ...DEFAULT_EE_SETTINGS, remoteSyncBranch: "main" });

      expect(
        await screen.findByTestId("git-sync-controls"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Set up git integration" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("sidebar rendering", () => {
    it("should render the sidebar with navigation tabs", async () => {
      setup(DEFAULT_EE_SETTINGS);

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByText("Semantic layer")).toBeInTheDocument();
    });

    it("should render content area", async () => {
      setup(DEFAULT_EE_SETTINGS);

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByTestId("content")).toBeInTheDocument();
    });
  });

  describe("tests tab", () => {
    const enterprisePlugins = [
      ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
      "data-testing" as const,
    ];
    const TESTS_SETTINGS = {
      ...DEFAULT_EE_SETTINGS,
      enterprisePlugins,
      tokenFeatures: {
        ...DEFAULT_EE_SETTINGS.tokenFeatures,
        "transforms-testing": true,
      },
    };

    afterEach(() => {
      reinitialize();
    });

    it("shows one Tests tab under Tools that opens the suites, with the transforms-testing feature", async () => {
      setup(TESTS_SETTINGS);

      const nav = await screen.findByTestId("data-studio-nav");
      const tools = within(nav).getByRole("region", { name: "Tools" });
      expect(
        within(tools).getByRole("link", { name: "Tests" }),
      ).toHaveAttribute("href", "/data-studio/test-suites");
      expect(
        within(nav).queryByRole("link", { name: /Test suites|Test fixtures/ }),
      ).not.toBeInTheDocument();
    });

    it("hides the Tests tab without the transforms-testing feature", async () => {
      setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

      const nav = await screen.findByTestId("data-studio-nav");
      expect(
        within(nav).getByRole("link", { name: /SQL snippets/ }),
      ).toBeInTheDocument();
      expect(
        within(nav).queryByRole("link", { name: "Tests" }),
      ).not.toBeInTheDocument();
    });

    it.each([
      "/data-studio/test-suites",
      "/data-studio/test-suites/3",
      "/data-studio/test-suites/3/runs/9",
      "/data-studio/test-fixtures",
      "/data-studio/test-fixtures/1/tests",
    ])(
      "marks the Tests tab as the current page on %s",
      async (initialRoute) => {
        setup({ ...TESTS_SETTINGS, initialRoute });

        const nav = await screen.findByTestId("data-studio-nav");
        expect(
          within(nav).getByRole("link", { name: "Tests" }),
        ).toHaveAttribute("aria-current", "page");
        expect(
          within(nav).getByRole("link", { name: "Guide" }),
        ).not.toHaveAttribute("aria-current");
      },
    );

    it("shows each list under its tab, with Tests as the current page", async () => {
      mockGetBoundingClientRect({ width: 1000, height: 600 });
      setupListTestSuitesEndpoint([
        createMockTestSuite({ id: 3, name: "Nightly smoke" }),
      ]);
      setupListTestFixturesEndpoint([
        createMockTestFixture({ id: 1, name: "Paid orders" }),
      ]);
      setup({
        ...TESTS_SETTINGS,
        initialRoute: "/data-studio/test-suites",
        renderRoutes: () => (
          <Route path="data-studio">
            {PLUGIN_DATA_TESTING.getTestSuiteRoutes()}
            {PLUGIN_DATA_TESTING.getDataStudioTestFixtureRoutes()}
          </Route>
        ),
      });
      const nav = await screen.findByTestId("data-studio-nav");
      const testsTab = within(nav).getByRole("link", { name: "Tests" });

      expect(
        await screen.findByRole("row", { name: /Nightly smoke/ }),
      ).toBeInTheDocument();
      expect(screen.getByRole("tab", { name: "Suites" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(testsTab).toHaveAttribute("aria-current", "page");

      await userEvent.click(screen.getByRole("tab", { name: "Fixtures" }));

      expect(
        await screen.findByRole("row", { name: /Paid orders/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("row", { name: /Nightly smoke/ }),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("tab", { name: "Fixtures" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(testsTab).toHaveAttribute("aria-current", "page");
    });

    it("does not mark the Tests tab as the current page on another tab's page", async () => {
      setup({ ...TESTS_SETTINGS, initialRoute: "/data-studio/snippets" });

      const nav = await screen.findByTestId("data-studio-nav");
      expect(
        within(nav).getByRole("link", { name: "Tests" }),
      ).not.toHaveAttribute("aria-current");
      expect(
        within(nav).getByRole("link", { name: /SQL snippets/ }),
      ).toHaveAttribute("aria-current", "page");
    });
  });

  describe("transforms tab visibility", () => {
    const transformsReadySettings = {
      transformsSetupComplete: true,
      transformsEnabled: true,
    };

    it("should show Transforms tab for admins", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        ...transformsReadySettings,
        isAdmin: true,
      });

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });

    it("should show Transforms tab for data analyst", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        ...transformsReadySettings,
        isAdmin: false,
        isDataAnalyst: true,
      });

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });

    it("should hide Transforms tab for user who is neither admin nor data analyst", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        ...transformsReadySettings,
        isAdmin: false,
      });

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(
        screen.queryByLabelText("Data transformation"),
      ).not.toBeInTheDocument();
    });
  });

  describe("upsell gems", () => {
    afterEach(() => {
      reinitialize();
    });

    it("does not mark Data transformation as gated in pro self-hosted", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        enterprisePlugins: [
          ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
          "transforms",
        ],
        tokenFeatures: {
          ...DEFAULT_EE_SETTINGS.tokenFeatures,
          "transforms-basic": true,
        },
      });

      const nav = await screen.findByTestId("data-studio-nav");
      const dataAppsTab = within(nav).getByRole("link", { name: "Data apps" });
      expect(within(dataAppsTab).getByTestId("upsell-gem")).toBeInTheDocument();

      const transformsTab = within(nav).getByRole("link", {
        name: /Data transformation/,
      });
      expect(
        within(transformsTab).queryByTestId("upsell-gem"),
      ).not.toBeInTheDocument();
    });
  });

  describe("data apps tab", () => {
    const enterprisePlugins = [
      ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
      "data-apps" as const,
    ];
    const withDataApps = {
      ...DEFAULT_EE_SETTINGS,
      enterprisePlugins,
      tokenFeatures: {
        ...DEFAULT_EE_SETTINGS.tokenFeatures,
        "data-apps": true,
      },
    };

    afterEach(() => {
      reinitialize();
    });

    it("shows Data apps as an upsell without the data-apps feature", async () => {
      setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

      const dataAppsTab = await screen.findByRole("link", {
        name: "Data apps",
      });
      expect(within(dataAppsTab).getByTestId("upsell-gem")).toBeInTheDocument();
    });

    it("shows Data apps without an upsell with the data-apps feature", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        enterprisePlugins,
        tokenFeatures: {
          ...DEFAULT_EE_SETTINGS.tokenFeatures,
          "data-apps": true,
        },
      });

      const dataAppsTab = await screen.findByRole("link", {
        name: "Data apps",
      });
      expect(
        within(dataAppsTab).queryByTestId("upsell-gem"),
      ).not.toBeInTheDocument();
    });

    describe("Services tab", () => {
      const getTabNames = async () =>
        within(await screen.findByTestId("data-studio-nav"))
          .getAllByRole("link")
          .map((tab) => tab.getAttribute("aria-label"));

      it("shows Services above Data actions to admins with the data-apps feature", async () => {
        setup(withDataApps);

        const tabNames = await getTabNames();
        expect(tabNames.indexOf("Data actions")).toBeGreaterThan(0);
        expect(tabNames[tabNames.indexOf("Data actions") - 1]).toBe("Services");
        expect(screen.getByRole("link", { name: "Services" })).toHaveAttribute(
          "href",
          Urls.dataStudioServices(),
        );
      });

      it.each([
        {
          who: "without the data-apps feature",
          opts: { ...DEFAULT_EE_SETTINGS, enterprisePlugins },
        },
        { who: "from non-admins", opts: { ...withDataApps, isAdmin: false } },
      ])("hides Services $who", async ({ opts }) => {
        setup(opts);

        expect(await getTabNames()).toContain("Data actions");
        expect(
          screen.queryByRole("link", { name: "Services" }),
        ).not.toBeInTheDocument();
      });
    });
  });
});
