import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";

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

  describe("test fixtures tab visibility", () => {
    afterEach(() => {
      reinitialize();
    });

    it("shows the Test fixtures tab under Tools with the transforms-testing feature", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        enterprisePlugins: [
          ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
          "data-testing",
        ],
        tokenFeatures: {
          ...DEFAULT_EE_SETTINGS.tokenFeatures,
          "transforms-testing": true,
        },
      });

      const nav = await screen.findByTestId("data-studio-nav");
      const tools = within(nav).getByRole("region", { name: "Tools" });
      expect(
        within(tools).getByRole("link", { name: /Test fixtures/ }),
      ).toHaveAttribute("href", "/data-studio/test-fixtures");
    });

    it("hides the Test fixtures tab without the transforms-testing feature", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        enterprisePlugins: [
          ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
          "data-testing",
        ],
      });

      const nav = await screen.findByTestId("data-studio-nav");
      expect(
        within(nav).getByRole("link", { name: /SQL snippets/ }),
      ).toBeInTheDocument();
      expect(
        within(nav).queryByRole("link", { name: /Test fixtures/ }),
      ).not.toBeInTheDocument();
    });
  });

  describe("test fixtures tab selection", () => {
    const TEST_FIXTURES_SETTINGS = {
      ...DEFAULT_EE_SETTINGS,
      enterprisePlugins: [
        ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
        "data-testing" as const,
      ],
      tokenFeatures: {
        ...DEFAULT_EE_SETTINGS.tokenFeatures,
        "transforms-testing": true,
      },
    };

    afterEach(() => {
      reinitialize();
    });

    it.each([
      "/data-studio/test-fixtures",
      "/data-studio/test-fixtures/1/tests",
    ])(
      "marks the Test fixtures tab as the current page on %s",
      async (initialRoute) => {
        setup({ ...TEST_FIXTURES_SETTINGS, initialRoute });

        const nav = await screen.findByTestId("data-studio-nav");
        expect(
          within(nav).getByRole("link", { name: /Test fixtures/ }),
        ).toHaveAttribute("aria-current", "page");
      },
    );

    it("does not mark the Test fixtures tab as the current page on another tab's page", async () => {
      setup({
        ...TEST_FIXTURES_SETTINGS,
        initialRoute: "/data-studio/snippets",
      });

      const nav = await screen.findByTestId("data-studio-nav");
      expect(
        within(nav).getByRole("link", { name: /Test fixtures/ }),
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

    it("should show Transforms tab for a non-admin with transforms permission", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        ...transformsReadySettings,
        isAdmin: false,
        canAccessTransforms: true,
      });

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });

    it("should hide Transforms tab for a non-admin without transforms permission", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        ...transformsReadySettings,
        isAdmin: false,
        canAccessTransforms: false,
      });

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.queryByLabelText("Transforms")).not.toBeInTheDocument();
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
  });

  describe("test suites tab", () => {
    const enterprisePlugins = [
      ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
      "data-testing" as const,
    ];

    afterEach(() => {
      reinitialize();
    });

    it("hides Test suites without the transforms-testing feature", async () => {
      setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

      const tools = await screen.findByRole("region", { name: "Tools" });
      expect(
        within(tools).getByRole("link", { name: "Dependency graph" }),
      ).toBeInTheDocument();
      expect(
        within(tools).queryByRole("link", { name: "Test suites" }),
      ).not.toBeInTheDocument();
    });

    it("shows Test suites in Tools, selected on a suite page, with the transforms-testing feature", async () => {
      setup({
        ...DEFAULT_EE_SETTINGS,
        enterprisePlugins,
        tokenFeatures: {
          ...DEFAULT_EE_SETTINGS.tokenFeatures,
          "transforms-testing": true,
        },
        initialRoute: "/data-studio/test-suites/3/runs/9",
      });

      const tools = await screen.findByRole("region", { name: "Tools" });
      const suitesTab = within(tools).getByRole("link", {
        name: "Test suites",
      });
      expect(suitesTab).toHaveAttribute("href", "/data-studio/test-suites");
      expect(suitesTab).toHaveAttribute("aria-current", "page");
      expect(screen.getByRole("link", { name: "Guide" })).not.toHaveAttribute(
        "aria-current",
      );
    });
  });
});
