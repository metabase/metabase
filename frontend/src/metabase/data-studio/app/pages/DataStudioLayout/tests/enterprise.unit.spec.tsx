import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import * as Urls from "metabase/urls";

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

    describe.each([{ name: "Data apps", href: Urls.dataStudioDataApps() }])(
      "$name tab",
      ({ name, href }) => {
        it("shows the tab as an upsell without the data-apps feature", async () => {
          setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

          const tab = await screen.findByRole("link", { name });
          expect(tab).toHaveAttribute("href", href);
          expect(within(tab).getByTestId("upsell-gem")).toBeInTheDocument();
        });

        it("shows the tab without an upsell with the data-apps feature", async () => {
          setup(withDataApps);

          const tab = await screen.findByRole("link", { name });
          expect(tab).toHaveAttribute("href", href);
          expect(
            within(tab).queryByTestId("upsell-gem"),
          ).not.toBeInTheDocument();
        });

        it("hides the tab from non-admins", async () => {
          setup({ ...withDataApps, isAdmin: false });

          expect(
            await screen.findByTestId("data-studio-nav"),
          ).toBeInTheDocument();
          expect(screen.queryByRole("link", { name })).not.toBeInTheDocument();
        });
      },
    );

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

      it("hides Services without the data-apps feature", async () => {
        setup({ ...DEFAULT_EE_SETTINGS, enterprisePlugins });

        expect(await getTabNames()).toContain("Data actions");
        expect(
          screen.queryByRole("link", { name: "Services" }),
        ).not.toBeInTheDocument();
      });

      it("hides Services from non-admins", async () => {
        setup({ ...withDataApps, isAdmin: false });

        expect(await getTabNames()).toContain("Data actions");
        expect(
          screen.queryByRole("link", { name: "Services" }),
        ).not.toBeInTheDocument();
      });
    });
  });
});
