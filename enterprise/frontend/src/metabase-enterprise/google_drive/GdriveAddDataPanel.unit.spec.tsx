import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDatabaseListEndpoint,
  setupGdriveGetFolderEndpoint,
  setupGdriveServiceAccountEndpoint,
  setupTokenStatusEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, within } from "__support__/ui";
import { PLUGIN_STORAGE_SETUP } from "metabase/common/components/upsells/StoragePurchaseModal";
import { PLUGIN_UPLOAD_MANAGEMENT } from "metabase/plugins";
import type {
  Database,
  GdrivePayload,
  ICloudAddOnProduct,
  User,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { mockStorageCloudAddOn } from "metabase-types/api/mocks/add-ons";

const ADMIN = createMockUser({ is_superuser: true });
const REGULAR_USER = createMockUser({ is_superuser: false });

const DATABASE = createMockDatabase();
const STORAGE_DATABASE = createMockDatabase({ id: 2, is_attached_dwh: true });

const FOLDER_URL = "https://docs.example.com/your-spreadsheet";
const CONNECT_SUBTITLE =
  "Sync a spreadsheet or an entire Google Drive folder with your instance.";
const STORAGE_SUBTITLE =
  "To work with spreadsheets, you can add storage to your instance.";
const FOLDER_ERROR =
  "Please check that the folder is shared with the Metabase Service Account.";

type SetupOpts = {
  user?: User;
  databases?: Database[];
  addOns?: ICloudAddOnProduct[];
  status?: GdrivePayload["status"];
};

function setup({
  user = ADMIN,
  databases = [DATABASE, STORAGE_DATABASE],
  addOns = [],
  status,
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "is-hosted?": true,
    "show-google-sheets-integration": status != null,
    "store-url": "https://store.metabase.com",
    "token-features": createMockTokenFeatures({
      hosting: true,
      attached_dwh: databases.includes(STORAGE_DATABASE),
    }),
  });
  const settingsState = mockSettings(settings);
  setupEnterpriseOnlyPlugin("upload_management");
  setupTokenStatusEndpoint({ valid: true });
  setupDatabaseListEndpoint(databases);
  setupGdriveGetFolderEndpoint({ status, url: FOLDER_URL });
  setupGdriveServiceAccountEndpoint();
  fetchMock.get("path:/api/ee/cloud-add-ons/addons", addOns);

  renderWithProviders(
    <PLUGIN_STORAGE_SETUP.StorageSetupProvider>
      <PLUGIN_UPLOAD_MANAGEMENT.GdriveAddDataPanel onClose={jest.fn()} />
    </PLUGIN_STORAGE_SETUP.StorageSetupProvider>,
    { storeInitialState: { currentUser: user, settings: settingsState } },
  );
}

describe("GdriveAddDataPanel", () => {
  it.each([
    { name: "without storage", databases: [DATABASE] },
    { name: "with storage", databases: [DATABASE, STORAGE_DATABASE] },
  ])(
    "tells a regular user to contact the admin $name",
    async ({ databases }) => {
      setup({ user: REGULAR_USER, databases });

      expect(await screen.findByRole("alert")).toHaveTextContent(
        /To enable Google Sheets import, please contact your administrator/,
      );
      expectHeader("Connect Google Sheets", CONNECT_SUBTITLE);
    },
  );

  describe("without storage", () => {
    it("links an admin to the store when storage cannot be purchased in the app", async () => {
      setup({ databases: [DATABASE] });

      const link = await screen.findByRole("link", {
        name: /Add Metabase Storage/,
      });
      const href = new URL(link.getAttribute("href") ?? "");
      expect(href.origin + href.pathname).toBe(
        "https://store.metabase.com/account/storage",
      );
      expect(href.searchParams.get("utm_campaign")).toBe("storage");
      expect(href.searchParams.get("utm_content")).toBe(
        "add-data-modal-sheets",
      );
      expectHeader("Connect Google Sheets", STORAGE_SUBTITLE);
    });

    it("lets an admin purchase storage in the app", async () => {
      setup({ databases: [DATABASE], addOns: [mockStorageCloudAddOn] });

      await userEvent.click(
        await screen.findByRole("button", { name: /Add Metabase Storage/ }),
      );

      const modal = await screen.findByRole("dialog", {
        name: "Add Metabase Storage",
      });
      expect(
        within(modal).getByText(
          /You will not be charged until you reach 1M stored rows/,
        ),
      ).toBeInTheDocument();
    });
  });

  describe("with storage", () => {
    it("shows an error when the connection status is missing", async () => {
      setup();

      await expectSyncError(FOLDER_ERROR);
      expectHeader("Connect Google Sheets", CONNECT_SUBTITLE);
    });

    it("prompts an admin to connect", async () => {
      setup({ status: "not-connected" });

      expect(
        await screen.findByRole("button", { name: "Connect" }),
      ).toBeEnabled();
      expectHeader("Connect Google Sheets", CONNECT_SUBTITLE);
    });

    it("shows that the connection is in progress", async () => {
      setup({ status: "initializing" });

      expect(
        await screen.findByRole("button", { name: "Connecting..." }),
      ).toBeEnabled();
    });

    it("shows an error when the connection fails", async () => {
      setup({ status: "error" });

      expect(
        await screen.findByRole("button", { name: "Something went wrong" }),
      ).toBeEnabled();
      await expectSyncError(FOLDER_ERROR);
    });

    it("offers more storage when the storage is full", async () => {
      setup({ status: "paused" });

      const alert = await expectSyncError(
        "Metabase Storage is full. Add more storage to continue syncing.",
      );
      expectHeader("Connect Google Sheets", STORAGE_SUBTITLE);
      expect(
        within(alert).getByRole("link", { name: "Add storage" }),
      ).toHaveAttribute("href", "https://store.metabase.com/account/storage");
      expect(
        within(alert).getByRole("link", { name: "Go to Google Drive" }),
      ).toHaveAttribute("href", FOLDER_URL);
    });

    it("shows the active connection", async () => {
      setup({ status: "active" });

      expect(
        await screen.findByText("Google Drive connected"),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Add new" }),
      ).toBeInTheDocument();
      expectHeader("Import Google Sheets", CONNECT_SUBTITLE);
    });
  });
});

function expectHeader(title: string, subtitle: string) {
  expect(screen.getByRole("heading", { name: title })).toBeInTheDocument();
  expect(screen.getByText(subtitle)).toBeInTheDocument();
}

async function expectSyncError(message: string) {
  const alert = await screen.findByRole("alert");
  expect(
    within(alert).getByText("Couldn't sync Google Sheets"),
  ).toBeInTheDocument();
  expect(within(alert).getByText(message)).toBeInTheDocument();
  return alert;
}
