import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import * as Urls from "metabase/urls";

import { setup } from "./setup";

describe("DataStudioLayout", () => {
  beforeEach(() => {
    fetchMock.removeRoutes();
    fetchMock.clearHistory();
    jest.clearAllMocks();
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("sidebar rendering", () => {
    it("should render the sidebar with navigation tabs", async () => {
      setup();

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByText("Connected data")).toBeInTheDocument();
    });

    it("should render the library tabs", async () => {
      setup();

      const nav = await screen.findByTestId("data-studio-nav");
      for (const label of [
        "Semantic layer",
        "SQL snippets",
        "Data actions",
        "Glossary",
      ]) {
        expect(within(nav).getByText(label)).toBeInTheDocument();
      }
      expect(
        within(nav).getByRole("link", { name: /SQL snippets/ }),
      ).toHaveAttribute("href", "/data-studio/snippets");
      expect(
        within(nav).getByRole("link", { name: /Data actions/ }),
      ).toHaveAttribute("href", "/data-studio/actions");
    });

    it("should render content area", async () => {
      setup();

      await waitFor(() => {
        expect(screen.getByTestId("data-studio-nav")).toBeInTheDocument();
      });

      expect(screen.getByTestId("content")).toBeInTheDocument();
    });
  });

  describe("transforms nav tab", () => {
    it("shows Data transformation when setup is incomplete", async () => {
      setup({ transformsSetupComplete: false, transformsEnabled: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });

    it("hides Data transformation when setup is complete but transforms are disabled", async () => {
      setup({ transformsSetupComplete: true, transformsEnabled: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Data transformation"),
      ).not.toBeInTheDocument();
    });

    it("shows Data transformation when transforms are enabled", async () => {
      setup({ transformsSetupComplete: true, transformsEnabled: true });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });

    it("shows Data transformation for non-admins when setup is incomplete", async () => {
      setup({
        isAdmin: false,
        transformsSetupComplete: false,
        transformsEnabled: false,
      });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
      expect(screen.queryByLabelText("Jobs")).not.toBeInTheDocument();
    });

    it("hides the transform nav tab for non-admins without access when setup is complete", async () => {
      setup({
        isAdmin: false,
        canAccessTransforms: false,
        transformsSetupComplete: true,
        transformsEnabled: true,
      });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Data transformation"),
      ).not.toBeInTheDocument();
    });

    it("shows Data transformation for non-admins with transform access when enabled", async () => {
      setup({
        isAdmin: false,
        canAccessTransforms: true,
        transformsSetupComplete: true,
        transformsEnabled: true,
      });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.getByLabelText("Data transformation")).toBeInTheDocument();
    });
  });
  describe("upsell gems", () => {
    it("marks Remote sync as gated but not Data transformation in OSS", async () => {
      setup();

      const nav = await screen.findByTestId("data-studio-nav");
      const remoteSyncTab = within(nav).getByRole("link", {
        name: /Git integration/,
      });
      expect(
        within(remoteSyncTab).getByTestId("upsell-gem"),
      ).toBeInTheDocument();

      const transformsTab = within(nav).getByRole("link", {
        name: /Data transformation/,
      });
      expect(transformsTab).toHaveAttribute("href", Urls.transformList());
      expect(
        within(transformsTab).queryByTestId("upsell-gem"),
      ).not.toBeInTheDocument();
    });
  });

  describe("settings tab", () => {
    it("shows Settings for admins after transform setup is complete", async () => {
      setup({ isAdmin: true, transformsSetupComplete: true });

      const tab = await screen.findByLabelText("Settings");
      expect(tab).toHaveAttribute("href", Urls.dataStudioSettings());
    });

    it("hides Settings before transform setup is complete", async () => {
      setup({ isAdmin: true, transformsSetupComplete: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.queryByLabelText("Settings")).not.toBeInTheDocument();
    });

    it("hides Settings for non-admins even after transform setup is complete", async () => {
      setup({
        isAdmin: false,
        canAccessTransforms: true,
        transformsSetupComplete: true,
        transformsEnabled: true,
      });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(screen.queryByLabelText("Settings")).not.toBeInTheDocument();
    });
  });

  describe("data apps tab", () => {
    it("shows Data apps as an upsell for admins", async () => {
      setup();

      const dataAppsTab = await screen.findByRole("link", {
        name: "Data apps",
      });
      expect(dataAppsTab).toHaveAttribute("href", Urls.dataStudioDataApps());
      expect(within(dataAppsTab).getByTestId("upsell-gem")).toBeInTheDocument();
    });

    it("hides Data apps from non-admins", async () => {
      setup({ isAdmin: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "Data apps" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("HTTP actions tab", () => {
    it("shows HTTP actions as an upsell for admins", async () => {
      setup();

      const httpActionsTab = await screen.findByRole("link", {
        name: "HTTP actions",
      });
      expect(httpActionsTab).toHaveAttribute(
        "href",
        Urls.dataStudioHttpActions(),
      );
      expect(
        within(httpActionsTab).getByTestId("upsell-gem"),
      ).toBeInTheDocument();
    });

    it("hides HTTP actions from non-admins", async () => {
      setup({ isAdmin: false });

      expect(await screen.findByTestId("data-studio-nav")).toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "HTTP actions" }),
      ).not.toBeInTheDocument();
    });
  });
});
