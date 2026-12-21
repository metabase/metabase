import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { PLUGIN_STORAGE_SETUP } from "metabase/common/components/upsells/StoragePurchaseModal";
import type {
  Database,
  ICloudAddOnProduct,
  Settings,
  User,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { mockStorageCloudAddOn } from "metabase-types/api/mocks/add-ons";

import { CSVPanel } from "./CSVPanel";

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

const DATABASE = createMockDatabase({
  uploads_enabled: false,
  can_upload: true,
});
const UPLOADS_DATABASE = createMockDatabase({
  uploads_enabled: true,
  can_upload: true,
});

const HOSTED_SETTINGS = createMockSettings({
  "is-hosted?": true,
  "store-url": "https://store.metabase.com",
  "token-features": createMockTokenFeatures({ hosting: true }),
});
const STORAGE_SETTINGS = createMockSettings({
  "is-hosted?": true,
  "token-features": createMockTokenFeatures({
    hosting: true,
    attached_dwh: true,
    advanced_permissions: true,
  }),
});

const NOT_PROVISIONED_MESSAGE =
  "You don't have storage provisioned yet. Refresh this page after 1-2 minutes.";

type SetupOpts = {
  user?: User;
  settings?: Settings;
  databases?: Database[];
  addOns?: ICloudAddOnProduct[];
};

function setup({
  user = ADMIN,
  settings = createMockSettings(),
  databases = [DATABASE],
  addOns = [],
}: SetupOpts = {}) {
  const settingsState = mockSettings(settings);
  if (settings["is-hosted?"]) {
    setupEnterpriseOnlyPlugin("upload_management");
  }
  if (settings["token-features"].advanced_permissions) {
    setupEnterpriseOnlyPlugin("application_permissions");
  }
  setupDatabaseListEndpoint(databases);
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ ...ROOT_COLLECTION, can_write: true }),
    ],
  });
  fetchMock.get("path:/api/ee/cloud-add-ons/addons", addOns);

  renderWithProviders(
    <PLUGIN_STORAGE_SETUP.StorageSetupProvider>
      <CSVPanel onClose={jest.fn()} />
    </PLUGIN_STORAGE_SETUP.StorageSetupProvider>,
    { storeInitialState: { currentUser: user, settings: settingsState } },
  );
}

describe("CSVPanel", () => {
  it("prompts an admin of a self-hosted instance to enable uploads", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: "Enable uploads" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("heading", { name: "Upload CSV files" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "To work with CSVs, enable file uploads in your database.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/Add Metabase Storage/)).not.toBeInTheDocument();
  });

  it("offers an admin of a hosted instance to enable uploads or add storage", async () => {
    setup({ settings: HOSTED_SETTINGS, addOns: [mockStorageCloudAddOn] });

    expect(
      await screen.findByRole("button", { name: /Add Metabase Storage/ }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Enable uploads" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/either enable file uploads in/),
    ).toBeInTheDocument();
  });

  it("links to the store when storage cannot be purchased in the app", async () => {
    setup({ settings: HOSTED_SETTINGS });

    expect(
      await screen.findByRole("link", { name: /Add Metabase Storage/ }),
    ).toHaveAttribute("href", expect.stringContaining("/account/storage"));
    expect(
      screen.getByRole("link", { name: "Enable uploads" }),
    ).toBeInTheDocument();
  });

  it("offers a settings manager to enable uploads when storage exists", async () => {
    setup({
      user: SETTINGS_MANAGER,
      settings: STORAGE_SETTINGS,
      databases: [
        DATABASE,
        createMockDatabase({ id: 2, is_attached_dwh: true, can_upload: false }),
      ],
    });

    expect(
      await screen.findByRole("link", { name: "Enable uploads" }),
    ).toBeInTheDocument();
  });

  it("tells an admin to refresh while the purchased storage is missing", async () => {
    setup({ settings: STORAGE_SETTINGS });

    expect(
      await screen.findByText(NOT_PROVISIONED_MESSAGE),
    ).toBeInTheDocument();
    expect(screen.queryByText("Enable uploads")).not.toBeInTheDocument();
    expect(screen.queryByText(/Add Metabase Storage/)).not.toBeInTheDocument();
    expect(screen.queryByText("Setting up storage")).not.toBeInTheDocument();
    expect(
      screen.queryByText("Storage setup didn't finish"),
    ).not.toBeInTheDocument();
  });

  it("keeps the uploader while the purchased storage is missing", async () => {
    setup({ settings: STORAGE_SETTINGS, databases: [UPLOADS_DATABASE] });

    expect(
      await screen.findByText("Drag and drop a file here"),
    ).toBeInTheDocument();
    expect(screen.queryByText(NOT_PROVISIONED_MESSAGE)).not.toBeInTheDocument();
  });

  it("tells a regular user to contact the admin to enable uploads", async () => {
    setup({
      user: REGULAR_USER,
      settings: createMockSettings({ "admin-email": "admin@example.com" }),
    });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "To enable CSV file upload, please contact your administrator at admin@example.com.",
    );
    expect(
      screen.getByText("Work with CSVs, just like with any other data source."),
    ).toBeInTheDocument();
  });

  it("tells a regular user without upload permissions to contact the admin", async () => {
    setup({
      user: REGULAR_USER,
      databases: [
        createMockDatabase({ uploads_enabled: true, can_upload: false }),
      ],
    });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      /You are not permitted to upload CSV files/,
    );
  });

  it("lets a regular user with upload permissions upload a file", async () => {
    setup({ user: REGULAR_USER, databases: [UPLOADS_DATABASE] });

    expect(
      await screen.findByText("Drag and drop a file here"),
    ).toBeInTheDocument();
  });
});
