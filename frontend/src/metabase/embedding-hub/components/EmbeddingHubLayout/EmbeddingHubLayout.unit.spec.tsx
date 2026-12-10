import userEvent from "@testing-library/user-event";

import {
  setupPropertiesEndpoints,
  setupSdkOutdatedReactHostsEndpoint,
  setupSettingsEndpoints,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { EmbeddingHubLayout } from "./EmbeddingHubLayout";

jest.mock("metabase/embedding/themes/hooks", () => ({
  useEnsureDefaultEmbeddingThemes: jest.fn(),
}));

jest.mock("metabase/nav/components/AppSwitcher", () => ({
  AppSwitcher: () => null,
}));

const TABS = [
  { label: "Get started", href: "/embedding/get-started" },
  { label: "Security", href: "/embedding/security" },
  { label: "Authentication", href: "/embedding/authentication" },
  { label: "Permissions", href: "/embedding/permissions" },
  { label: "Tenancy", href: "/embedding/tenancy" },
  { label: "Appearance", href: "/embedding/appearance" },
  { label: "Localization", href: "/embedding/localization" },
];

type SetupOptions = {
  initialRoute?: string;
  isNavbarOpened?: boolean;
};

function setup({
  initialRoute = "/embedding/get-started",
  isNavbarOpened = true,
}: SetupOptions = {}) {
  const tokenFeatures = createMockTokenFeatures();

  setupSettingsEndpoints([]);
  setupSdkOutdatedReactHostsEndpoint([]);
  setupPropertiesEndpoints(
    createMockSettings({ "token-features": tokenFeatures }),
  );
  setupUserKeyValueEndpoints({
    namespace: "embedding_hub",
    key: "isNavbarOpened",
    value: isNavbarOpened,
  });

  return renderWithProviders(
    <Route path="/embedding" element={<EmbeddingHubLayout />}>
      <Route path="get-started">
        <Route index element={<div>{"Get started body"}</div>} />
        <Route
          path="permissions"
          element={<div>{"Permissions wizard body"}</div>}
        />
      </Route>
      <Route path="security" element={<div>{"Security body"}</div>} />
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings({ "token-features": tokenFeatures }),
      }),
    },
  );
}

function findNav() {
  return screen.findByRole("navigation", { name: "Embedding hub" });
}

describe("EmbeddingHubLayout", () => {
  it("renders every tab, in design order, each linking to its own path", async () => {
    setup();

    const nav = await findNav();
    const links = within(nav).getAllByRole("link");

    expect(
      links.map((link) => ({
        label: link.getAttribute("aria-label"),
        href: link.getAttribute("href"),
      })),
    ).toEqual(TABS);
  });

  it("shows a gem on the paid tabs, none on Get started, Security or Permissions", async () => {
    setup();

    const nav = await findNav();
    const gemTabs = ["Authentication", "Tenancy", "Appearance", "Localization"];
    const freeTabs = ["Get started", "Security", "Permissions"];

    for (const label of gemTabs) {
      expect(
        within(
          await within(nav).findByRole("link", { name: label }),
        ).getByTestId("upsell-gem"),
      ).toBeInTheDocument();
    }

    for (const label of freeTabs) {
      expect(
        within(
          await within(nav).findByRole("link", { name: label }),
        ).queryByTestId("upsell-gem"),
      ).not.toBeInTheDocument();
    }
  });

  it("opens Get started from the Security tab", async () => {
    const { router } = setup({ initialRoute: "/embedding/security" });

    expect(await screen.findByText("Security body")).toBeInTheDocument();

    await userEvent.click(
      within(await findNav()).getByRole("link", { name: "Get started" }),
    );

    expect(await screen.findByText("Get started body")).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/embedding/get-started");
  });

  it("keeps Get started current on the setup wizard sub-pages", async () => {
    setup({ initialRoute: "/embedding/get-started/permissions" });

    const nav = await findNav();

    // The wizard belongs to Get started, so the nav must not go blank there.
    expect(
      await within(nav).findByRole("link", { name: "Get started" }),
    ).toHaveAttribute("aria-current", "page");
  });

  it("does not light up Permissions on the permissions wizard", async () => {
    setup({ initialRoute: "/embedding/get-started/permissions" });

    const nav = await findNav();

    // The wizard belongs to Get started, so Permissions must not claim it.
    expect(
      await within(nav).findByRole("link", { name: "Permissions" }),
    ).not.toHaveAttribute("aria-current");
  });

  it("keeps the width cap on the permissions wizard", async () => {
    setup({ initialRoute: "/embedding/get-started/permissions" });

    await screen.findByText("Permissions wizard body");

    expect(screen.getByTestId("embedding-hub-content-cap")).toBeInTheDocument();
  });

  describe("New embed button", () => {
    it("shows its label while the navbar is open", async () => {
      setup({ isNavbarOpened: true });

      expect(
        await screen.findByRole("button", { name: "New embed" }),
      ).toHaveTextContent("New embed");
    });

    it("collapses to the icon alone once the navbar is closed", async () => {
      setup({ isNavbarOpened: false });

      const button = await screen.findByRole("button", { name: "New embed" });

      expect(button).toHaveTextContent("");
    });
  });
});
