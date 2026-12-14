import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpoint,
  setupEnginesEndpoint,
  setupPropertiesEndpoints,
  setupTokenStatusEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type {
  Database,
  ICloudAddOnProduct,
  Settings,
  User,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockEngines,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { mockStorageCloudAddOn } from "metabase-types/api/mocks/add-ons";

import type { AddDataTab } from "../../types";

import { AddDataModal } from "./AddDataModal";

const ADMIN = createMockUser({ is_superuser: true });
const REGULAR_USER = createMockUser({ is_superuser: false });
const SETTINGS_MANAGER = createMockUser({
  is_superuser: false,
  permissions: {
    can_access_setting: true,
    can_access_monitoring: false,
    can_access_subscription: false,
  },
});

const UPLOADS_DATABASE = createMockDatabase({
  uploads_enabled: true,
  can_upload: true,
});
const STORAGE_DATABASE = createMockDatabase({ id: 2, is_attached_dwh: true });

const HOSTED_SETTINGS = createMockSettings({
  "is-hosted?": true,
  "token-features": createMockTokenFeatures({ hosting: true }),
});
const ADVANCED_PERMISSIONS_SETTINGS = createMockSettings({
  "token-features": createMockTokenFeatures({ advanced_permissions: true }),
});

type SetupOpts = {
  user?: User;
  settings?: Settings;
  databases?: Database[];
  addOns?: ICloudAddOnProduct[];
  initialTab?: AddDataTab;
  opened?: boolean;
};

function setup({
  user = ADMIN,
  settings = createMockSettings(),
  databases = [createMockDatabase()],
  addOns = [],
  initialTab,
  opened = true,
}: SetupOpts = {}) {
  const settingsState = mockSettings(settings);
  if (settings["is-hosted?"]) {
    setupEnterpriseOnlyPlugin("upload_management");
  }
  if (settings["token-features"].advanced_permissions) {
    setupEnterpriseOnlyPlugin("application_permissions");
  }
  setupPropertiesEndpoints(settings);
  setupTokenStatusEndpoint({ valid: true });
  setupDatabaseListEndpoint(databases);
  setupEnginesEndpoint(createMockEngines());
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ ...ROOT_COLLECTION, can_write: true }),
    ],
  });
  fetchMock.get("path:/api/ee/cloud-add-ons/addons", addOns);

  const onClose = jest.fn();
  const getModal = (tab?: AddDataTab) => (
    <AddDataModal initialTab={tab} opened={opened} onClose={onClose} />
  );
  const { rerender } = renderWithProviders(getModal(initialTab), {
    storeInitialState: { currentUser: user, settings: settingsState },
  });

  return {
    onClose,
    rerenderWithTab: (tab?: AddDataTab) => rerender(getModal(tab)),
  };
}

const getTab = (name: string) =>
  screen.getByRole("tab", { name: new RegExp(`${name}$`) });

describe("AddDataModal", () => {
  it("renders when opened", () => {
    setup();

    expect(
      screen.getByRole("dialog", { name: "Add data" }),
    ).toBeInTheDocument();
  });

  it("does not render when not opened", () => {
    setup({ opened: false });

    expect(
      screen.queryByRole("dialog", { name: "Add data" }),
    ).not.toBeInTheDocument();
  });

  it("calls onClose when the close button is clicked", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(onClose).toHaveBeenCalled();
  });

  describe("tabs", () => {
    it("selects the database tab by default and allows changing tabs", async () => {
      setup();
      expect(getTab("Database")).toHaveAttribute("aria-selected", "true");

      await userEvent.click(getTab("CSV"));

      expect(getTab("Database")).toHaveAttribute("aria-selected", "false");
      expect(getTab("CSV")).toHaveAttribute("aria-selected", "true");
    });

    it("keeps the tab selected when it is clicked again", async () => {
      setup();

      await userEvent.click(getTab("Database"));

      expect(getTab("Database")).toHaveAttribute("aria-selected", "true");
    });

    it("follows the initial tab when it changes", () => {
      const { rerenderWithTab } = setup({ initialTab: "csv" });
      expect(getTab("CSV")).toHaveAttribute("aria-selected", "true");

      rerenderWithTab("db");

      expect(getTab("Database")).toHaveAttribute("aria-selected", "true");
    });

    it("returns to the initial tab when the modal is reopened with it", async () => {
      const { rerenderWithTab } = setup({ initialTab: "db" });
      await userEvent.click(getTab("CSV"));
      expect(getTab("CSV")).toHaveAttribute("aria-selected", "true");

      rerenderWithTab(undefined);
      rerenderWithTab("db");

      expect(getTab("Database")).toHaveAttribute("aria-selected", "true");
    });

    it("does not offer Google Sheets on self-hosted instances", () => {
      setup();

      expect(getTab("CSV")).toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: /Google Sheets$/ }),
      ).not.toBeInTheDocument();
    });

    it("offers every tab to a regular user on a hosted instance", () => {
      setup({ user: REGULAR_USER, settings: HOSTED_SETTINGS });

      expect(getTab("Database")).toBeInTheDocument();
      expect(getTab("CSV")).toBeInTheDocument();
      expect(getTab("Google Sheets")).toBeInTheDocument();
    });
  });

  describe("header links", () => {
    it("links an admin to the databases page", () => {
      setup({ user: ADMIN });

      expect(
        screen.getByRole("link", { name: "Manage databases" }),
      ).toBeInTheDocument();
    });

    it.each([
      { name: "a regular user", user: REGULAR_USER },
      { name: "a settings manager", user: SETTINGS_MANAGER },
    ])("does not link $name to the databases page", async ({ user }) => {
      setup({ user, settings: ADVANCED_PERMISSIONS_SETTINGS });

      expect(
        await screen.findByRole("heading", { name: "Add a database" }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Manage databases")).not.toBeInTheDocument();
    });

    it("links an admin to the uploads settings once uploads are enabled", async () => {
      setup({ databases: [UPLOADS_DATABASE], initialTab: "csv" });

      expect(
        await screen.findByRole("link", { name: "Manage uploads" }),
      ).toBeInTheDocument();
    });

    it("does not link to the uploads settings while uploads are disabled", async () => {
      setup({ initialTab: "csv" });

      expect(
        await screen.findByRole("link", { name: "Enable uploads" }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Manage uploads")).not.toBeInTheDocument();
    });

    it("does not link a regular user to the uploads settings", async () => {
      setup({
        user: REGULAR_USER,
        databases: [UPLOADS_DATABASE],
        initialTab: "csv",
      });

      expect(
        await screen.findByText("Drag and drop a file here"),
      ).toBeInTheDocument();
      expect(screen.queryByText("Manage uploads")).not.toBeInTheDocument();
    });

    it.each([true, false])(
      "links a settings manager to the uploads settings when can_upload is %s",
      async (canUpload) => {
        setup({
          user: SETTINGS_MANAGER,
          settings: ADVANCED_PERMISSIONS_SETTINGS,
          databases: [
            createMockDatabase({
              uploads_enabled: true,
              can_upload: canUpload,
            }),
          ],
          initialTab: "csv",
        });

        expect(
          await screen.findByRole("link", { name: "Manage uploads" }),
        ).toBeInTheDocument();
      },
    );

    it("links an admin to the imports settings once storage exists", async () => {
      setup({
        settings: HOSTED_SETTINGS,
        databases: [STORAGE_DATABASE],
        initialTab: "gsheets",
      });

      expect(
        await screen.findByRole("link", { name: "Manage imports" }),
      ).toBeInTheDocument();
    });

    it("does not link an admin to the imports settings without storage", async () => {
      setup({ settings: HOSTED_SETTINGS, initialTab: "gsheets" });

      expect(
        await screen.findByRole("link", { name: /Add Metabase Storage/ }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Manage imports")).not.toBeInTheDocument();
    });

    it("does not link a regular user to the imports settings", async () => {
      setup({
        user: REGULAR_USER,
        settings: HOSTED_SETTINGS,
        databases: [STORAGE_DATABASE],
        initialTab: "gsheets",
      });

      expect(await screen.findByRole("alert")).toHaveTextContent(
        /To enable Google Sheets import, please contact your administrator/,
      );
      expect(screen.queryByText("Manage imports")).not.toBeInTheDocument();
    });
  });

  it("replaces itself with the storage purchase modal and comes back on cancel", async () => {
    setup({
      settings: HOSTED_SETTINGS,
      addOns: [mockStorageCloudAddOn],
      initialTab: "csv",
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Add Metabase Storage/ }),
    );
    const purchaseModal = await screen.findByRole("dialog", {
      name: "Add Metabase Storage",
    });
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: "Add data" }),
      ).not.toBeInTheDocument();
    });

    await userEvent.click(
      within(purchaseModal).getByRole("button", { name: "Cancel" }),
    );

    expect(
      await screen.findByRole("dialog", { name: "Add data" }),
    ).toBeInTheDocument();
    expect(await screen.findByText("Enable uploads")).toBeInTheDocument();
  });
});
