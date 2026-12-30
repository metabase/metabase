import {
  createMockAdminAppState,
  createMockAdminState,
  createMockSettingsState,
  createMockState,
} from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { UpsellTenants } from "metabase/admin/upsells/UpsellTenants";
import { createTenantsRouteGuard } from "metabase/admin/utils";
import { Route } from "metabase/router";
import type { EmbeddingHomepageStatus } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { AdminPeopleApp } from "./AdminPeopleApp";

interface SetupOpts {
  activeUsersCount?: number;
  ssoEnabled?: boolean;
  isSuperUser?: boolean;
  useTenants?: boolean;
  setupEmbeddingAutoenabled?: boolean;
  embeddingHomepage?: "hidden" | "visible" | "dismissed";
  hasTenantsFeature?: boolean;
}

const setup = async (inputSetupOpts?: Partial<SetupOpts>) => {
  const defaultSetupOpts: SetupOpts = {
    activeUsersCount: 50,
    ssoEnabled: false,
    isSuperUser: true,
    useTenants: false,
    setupEmbeddingAutoenabled: false,
    embeddingHomepage: "hidden",
    hasTenantsFeature: false,
  };
  const setupOpts = Object.assign(defaultSetupOpts, inputSetupOpts ?? {});

  const state = createMockState({
    currentUser: createMockUser({
      is_superuser: setupOpts.isSuperUser,
    }),
    settings: createMockSettingsState({
      "active-users-count": setupOpts.activeUsersCount,
      "embedding-homepage":
        // Unjustified type cast. FIXME
        setupOpts.embeddingHomepage as EmbeddingHomepageStatus,
      "setup-embedding-autoenabled": setupOpts.setupEmbeddingAutoenabled,
      "use-tenants": setupOpts.useTenants,
      "token-features": createMockTokenFeatures({
        sso_saml: setupOpts.ssoEnabled,
        tenants: setupOpts.hasTenantsFeature,
      }),
    }),
  });

  renderWithProviders(
    <Route path="/" element={<AdminPeopleApp />}>
      <Route index element={<>empty</>} />
    </Route>,
    {
      storeInitialState: state,
      withRouter: true,
    },
  );
};

const setupTenantRoute = async (
  initialRoute: string,
  {
    setupEmbeddingAutoenabled = true,
  }: { setupEmbeddingAutoenabled?: boolean } = {},
) => {
  const state = createMockState({
    admin: createMockAdminState({
      app: createMockAdminAppState({
        paths: [
          { key: "people", getName: () => "People", path: "/admin/people" },
        ],
      }),
    }),
    currentUser: createMockUser({
      is_superuser: true,
    }),
    settings: createMockSettingsState({
      "setup-embedding-autoenabled": setupEmbeddingAutoenabled,
      "use-tenants": false,
      "token-features": createMockTokenFeatures({
        tenants: false,
      }),
    }),
  });

  const TenantsRouteGuard = createTenantsRouteGuard();

  const { router } = renderWithProviders(
    <Route path="/admin/people" element={<AdminPeopleApp />}>
      <Route index element={<>internal people</>} />
      <Route path="tenants" element={<TenantsRouteGuard />}>
        <Route path="groups" element={<UpsellTenants />} />
        <Route path="people" element={<UpsellTenants />} />
        <Route index element={<UpsellTenants />} />
      </Route>
    </Route>,
    {
      initialRoute,
      storeInitialState: state,
      withRouter: true,
    },
  );

  return { router };
};

describe("AdminPeopleApp", () => {
  describe("sidebar", () => {
    it("should render only internal people and groups links if tenants is disabled", async () => {
      await setup();

      await assertNavLink("People", "/admin/people");
      await assertNavLink("Groups", "/admin/people/groups");
      expect(screen.queryByText("Tenants")).not.toBeInTheDocument();
      expect(screen.queryByText("Tenant users")).not.toBeInTheDocument();
    });

    it("should render both internal and external people links if tenants is enabled", async () => {
      await setup({ useTenants: true });

      await assertNavLink("Internal users", "/admin/people");
      await assertNavLink("Internal groups", "/admin/people/groups");
      await assertNavLink("Tenants", "/admin/people/tenants");
      await assertNavLink("Tenant users", "/admin/people/tenants/people");
    });

    it("should render a tenant upsell link for embedding setup instances without tenants", async () => {
      await setup({ setupEmbeddingAutoenabled: true });

      const tenantsLink = await assertNavLink(
        "Tenants",
        "/admin/people/tenants",
      );

      expect(within(tenantsLink).getByTestId("upsell-gem")).toBeInTheDocument();
    });

    it("should render tenant upsell links when only the legacy embedding homepage signal is present", async () => {
      await setup({ embeddingHomepage: "visible" });

      const tenantsLink = await assertNavLink(
        "Tenants",
        "/admin/people/tenants",
      );

      expect(within(tenantsLink).getByTestId("upsell-gem")).toBeInTheDocument();
    });
  });

  describe("tenant upsell routes", () => {
    it("should render the tenant upsell on /admin/people/tenants", async () => {
      await setupTenantRoute("/admin/people/tenants");

      expect(
        await screen.findByText("Use a multi-tenant user strategy"),
      ).toBeInTheDocument();
    });

    it.each([
      "/admin/people/tenants",
      "/admin/people/tenants/groups",
      "/admin/people/tenants/people",
    ])(
      "should send %s back to the internal people page without the tenants feature",
      async (initialRoute) => {
        const { router } = await setupTenantRoute(initialRoute, {
          setupEmbeddingAutoenabled: false,
        });

        expect(await screen.findByText("internal people")).toBeInTheDocument();
        expect(router?.location.pathname).toBe("/admin/people");
        expect(
          screen.queryByText("Use a multi-tenant user strategy"),
        ).not.toBeInTheDocument();
      },
    );
  });

  describe("nudge to pro", () => {
    const nudgeText = /tired of manually managing people/i;

    it("should be visible when user is admin, has 50 active users, and SSO is not available", async () => {
      await setup();
      expect(screen.getByText(nudgeText)).toBeInTheDocument();
      const link = screen.getByRole("link", { name: /try metabase pro/i });
      expect(link).toBeInTheDocument();
      const url = new URL(link.getAttribute("href") ?? "");
      expect(url.origin + url.pathname).toBe(
        "https://store.staging.metabase.com/upgrade",
      );
      expect(url.searchParams.get("utm_campaign")).toBe("sso");
      expect(url.searchParams.get("utm_content")).toBe(
        "people-groups-settings",
      );
      expect(url.searchParams.get("utm_users")).toBe("50");
      expect(url.searchParams.get("email")).toBe("user@metabase.test");
    });

    it("should not be visible with less than 50 users", async () => {
      await setup({ activeUsersCount: 10 });
      expect(screen.queryByText(nudgeText)).not.toBeInTheDocument();
    });

    it("should not be visible when user is not admin", async () => {
      await setup({ isSuperUser: false });
      expect(screen.queryByText(nudgeText)).not.toBeInTheDocument();
    });

    it("should not be visible when SSO is already available", async () => {
      await setup({ ssoEnabled: true });
      expect(screen.queryByText(nudgeText)).not.toBeInTheDocument();
    });
  });
});

async function assertNavLink(linkText: string, linkHref: string) {
  const linkLabel = await screen.findByText(linkText);
  const link =
    linkLabel.closest("a") ?? document.querySelector(`a[href="${linkHref}"]`);

  expect(link).toBeInTheDocument();
  expect(link).toHaveAttribute("href", linkHref);

  // Unjustified type cast. FIXME
  return link as HTMLElement;
}
