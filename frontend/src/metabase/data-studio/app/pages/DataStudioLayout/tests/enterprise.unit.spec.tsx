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

  describe("HTTP actions tab", () => {
    const enterprisePlugins = [
      ...(DEFAULT_EE_SETTINGS.enterprisePlugins ?? []),
      "data-apps" as const,
      "http-actions" as const,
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

    it("shows HTTP actions in the Library group for admins", async () => {
      setup(withDataApps);

      const nav = await screen.findByTestId("data-studio-nav");
      const labels = within(nav)
        .getAllByRole("link")
        .map((link) => link.textContent);
      expect(labels.indexOf("HTTP actions")).toBe(
        labels.indexOf("Data actions") + 1,
      );
      const httpActionsTab = within(nav).getByRole("link", {
        name: "HTTP actions",
      });
      expect(httpActionsTab).toHaveAttribute(
        "href",
        "/data-studio/http-actions",
      );
      expect(
        within(httpActionsTab).queryByTestId("upsell-gem"),
      ).not.toBeInTheDocument();
    });

    it("shows HTTP actions as an upsell without the data-apps feature", async () => {
      setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

      const httpActionsTab = await screen.findByRole("link", {
        name: "HTTP actions",
      });
      expect(httpActionsTab).toHaveAttribute(
        "href",
        "/data-studio/http-actions",
      );
      expect(
        within(httpActionsTab).getByTestId("upsell-gem"),
      ).toBeInTheDocument();
    });

    it("hides HTTP actions from non-admins", async () => {
      setup({ ...withDataApps, isAdmin: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "HTTP actions" }),
      ).not.toBeInTheDocument();
    });
  });
});
