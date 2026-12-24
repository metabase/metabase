import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupHealthChecksEndpoint,
  setupHealthChecksErrorEndpoint,
  setupRecheckHealthChecksEndpoint,
  setupRecheckHealthChecksErrorEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import type {
  HealthCheck,
  HealthCheckId,
  HealthCheckItem,
} from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
  createMockVersion,
} from "metabase-types/api/mocks";
import {
  createMockHealthCheck,
  createMockHealthCheckItem,
} from "metabase-types/api/mocks/security-center";

import * as analytics from "../../analytics";
import { REFRESH_POLLING_INTERVAL_MS } from "../hooks/use-health-checks";

import { HealthChecksPage } from "./HealthChecksPage";

const FAILING_CHECK = createMockHealthCheck({
  id: "encryption-secret-key",
  title: "Encryption key",
  severity: "high",
  status: "fail",
  requires_restart: true,
  remediation: "Set the encryption key.",
  docs: { page: "databases/encrypting-details-at-rest" },
  items: [createMockHealthCheckItem({ status: "fail", message: "Not set" })],
});

const UNKNOWN_CHECK = createMockHealthCheck({
  id: "supported-version",
  title: "Supported version",
  severity: "high",
  status: "unknown",
  items: [
    createMockHealthCheckItem({
      status: "unknown",
      message: "No version info",
    }),
  ],
});

const PASSING_CHECK = createMockHealthCheck({
  id: "https-redirect",
  title: "HTTPS redirect",
  status: "pass",
  items: [
    createMockHealthCheckItem({ status: "pass", message: "Redirect is on" }),
  ],
});

interface SetupOpts {
  checks: HealthCheck[];
  refreshing?: boolean;
  showMetabaseLinks?: boolean;
  isAdmin?: boolean;
}

const setup = async ({
  checks,
  refreshing = false,
  showMetabaseLinks = true,
  isAdmin = true,
}: SetupOpts) => {
  setupHealthChecksEndpoint(checks, { refreshing });

  const settings = mockSettings({
    version: createMockVersion({ tag: "v1.59.3" }),
    "show-metabase-links": showMetabaseLinks,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");

  renderWithProviders(
    <Route
      path="*"
      element={
        <>
          <HealthChecksPage />
          <UndoListing />
        </>
      }
    />,
    {
      withRouter: true,
      storeInitialState: {
        settings,
        currentUser: createMockUser({
          is_superuser: isAdmin,
          permissions: { can_access_monitoring: !isAdmin },
        }),
      },
    },
  );

  await waitForLoaderToBeRemoved();
};

const getCardTitles = () =>
  screen
    .getAllByTestId(/^health-check-card-/)
    .map((card) => within(card).getByRole("heading").textContent);

const openGroup = async (name: RegExp) => {
  await userEvent.click(screen.getByRole("button", { name }));
};

const showDetails = async (checkId: HealthCheckId) => {
  await userEvent.click(
    within(screen.getByTestId(`health-check-card-${checkId}`)).getByRole(
      "button",
      { name: "Show details" },
    ),
  );
};

describe("HealthChecksPage", () => {
  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("shows how many checks pass", async () => {
    await setup({ checks: [FAILING_CHECK, UNKNOWN_CHECK] });

    expect(screen.getByText("0 of 2 health checks pass")).toBeInTheDocument();
  });

  it("uses the singular verb when one check passes", async () => {
    await setup({ checks: [FAILING_CHECK, UNKNOWN_CHECK, PASSING_CHECK] });

    expect(screen.getByText("1 of 3 health checks passes")).toBeInTheDocument();
  });

  it("shows the all clear state only when every check passes", async () => {
    await setup({ checks: [PASSING_CHECK] });

    expect(screen.getByText("All health checks pass")).toBeInTheDocument();
    expect(screen.queryByTestId(/^health-check-card-/)).not.toBeInTheDocument();

    await openGroup(/Passed/);

    expect(screen.getByText("HTTPS redirect")).toBeInTheDocument();
  });

  it("does not show all clear when a check couldn't run", async () => {
    await setup({ checks: [UNKNOWN_CHECK, PASSING_CHECK] });

    expect(
      screen.queryByText("All health checks pass"),
    ).not.toBeInTheDocument();
  });

  it("shows an empty state when no checks apply", async () => {
    await setup({ checks: [] });

    expect(
      screen.getByText("No health checks apply to this instance."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("All health checks pass"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "sync icon Refresh" }),
    ).not.toBeInTheDocument();
  });

  it("opens failing checks and collapses the other groups", async () => {
    await setup({ checks: [FAILING_CHECK, UNKNOWN_CHECK, PASSING_CHECK] });

    expect(getCardTitles()).toEqual(["Encryption key"]);

    await openGroup(/Couldn't check/);

    expect(getCardTitles()).toEqual(["Encryption key", "Supported version"]);
  });

  it("shows empty groups as disabled", async () => {
    await setup({ checks: [FAILING_CHECK] });

    expect(
      screen.getByRole("button", { name: /Couldn't check/ }),
    ).toBeDisabled();
    expect(screen.getByRole("button", { name: /Passed/ })).toBeDisabled();
  });

  it("shows an empty failing group as disabled", async () => {
    await setup({ checks: [UNKNOWN_CHECK] });

    expect(screen.getByRole("button", { name: /Failing/ })).toBeDisabled();
    expect(screen.queryByTestId(/^health-check-card-/)).not.toBeInTheDocument();
  });

  it("does not offer details for a check without items", async () => {
    await setup({ checks: [{ ...FAILING_CHECK, items: [] }] });

    expect(
      within(
        screen.getByTestId(`health-check-card-${FAILING_CHECK.id}`),
      ).queryByRole("button", { name: "Show details" }),
    ).not.toBeInTheDocument();
  });

  it("toggles the items of a check", async () => {
    await setup({ checks: [FAILING_CHECK] });

    expect(screen.queryByText("Not set")).not.toBeInTheDocument();

    await showDetails(FAILING_CHECK.id);

    expect(screen.getByText("Not set")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Hide details" }));

    expect(screen.queryByText("Not set")).not.toBeInTheDocument();
  });

  it("sorts checks by severity inside a group", async () => {
    await setup({
      checks: [
        {
          ...FAILING_CHECK,
          id: "scim-provisioning",
          title: "Low",
          severity: "low",
        },
        {
          ...FAILING_CHECK,
          id: "sso-login",
          title: "Medium",
          severity: "medium",
        },
        {
          ...FAILING_CHECK,
          id: "supported-version",
          title: "Critical",
          severity: "critical",
        },
        {
          ...FAILING_CHECK,
          id: "session-secret-key",
          title: "High",
          severity: "high",
        },
      ],
    });

    expect(getCardTitles()).toEqual(["Critical", "High", "Medium", "Low"]);
  });

  it("shows how to fix a failing check and that it needs a restart", async () => {
    await setup({ checks: [FAILING_CHECK] });

    expect(screen.getByText("How to fix")).toBeInTheDocument();
    expect(screen.getByText("Set the encryption key.")).toBeInTheDocument();
    expect(screen.getByText("Requires a restart")).toBeInTheDocument();
  });

  it.each([
    { check: PASSING_CHECK, group: /Passed/ },
    { check: UNKNOWN_CHECK, group: /Couldn't check/ },
  ])(
    "does not show how to fix a $check.status check",
    async ({ check, group }) => {
      await setup({
        checks: [{ ...check, id: "https-site-url", requires_restart: true }],
      });

      await openGroup(group);

      expect(screen.getByText(check.title)).toBeInTheDocument();
      expect(screen.queryByText("How to fix")).not.toBeInTheDocument();
      expect(screen.queryByText("Requires a restart")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "Open settings" }),
      ).not.toBeInTheDocument();
    },
  );

  it("lists failing items first and keeps passed items collapsed", async () => {
    await setup({
      checks: [
        {
          ...FAILING_CHECK,
          items: [
            createMockHealthCheckItem({ status: "pass", message: "Fine" }),
            createMockHealthCheckItem({ status: "unknown", message: "Unsure" }),
            createMockHealthCheckItem({ status: "fail", message: "Broken" }),
          ],
        },
      ],
    });

    await showDetails(FAILING_CHECK.id);

    const getItemTexts = () =>
      screen
        .getAllByTestId("health-check-item")
        .map((item) => item.textContent);

    expect(getItemTexts()).toEqual(["Broken", "Unsure"]);

    await userEvent.click(screen.getByRole("button", { name: /Passed \(1\)/ }));

    expect(getItemTexts()).toEqual(["Broken", "Unsure", "Fine"]);
  });

  it("shows the items of a passing check without collapsing them", async () => {
    await setup({ checks: [PASSING_CHECK] });
    await openGroup(/Passed/);
    await showDetails(PASSING_CHECK.id);

    expect(screen.getByText("Redirect is on")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Passed \(1\)/ }),
    ).not.toBeInTheDocument();
  });

  it.each<{
    checkId: HealthCheckId;
    item: HealthCheckItem;
    actionName: string;
    href: string;
  }>([
    {
      checkId: "all-users-permissions",
      item: {
        status: "fail",
        entity_type: "collection",
        entity_id: "root",
        entity_name: "Our analytics",
      },
      actionName: "Open permissions",
      href: "/admin/permissions/collections/root",
    },
    {
      checkId: "all-users-permissions",
      item: {
        status: "fail",
        entity_type: "group",
        entity_id: 1,
        entity_name: "All Users",
      },
      actionName: "Open permissions",
      href: "/admin/permissions/data/group/1",
    },
    {
      checkId: "all-users-permissions",
      item: {
        status: "fail",
        entity_type: "database",
        entity_id: 3,
        entity_name: "Warehouse",
      },
      actionName: "Open permissions",
      href: "/admin/permissions/data/database/3",
    },
  ])(
    "links a $item.status $item.entity_type of $checkId to its page",
    async ({ checkId, item, actionName, href }) => {
      await setup({
        checks: [{ ...FAILING_CHECK, id: checkId, items: [item] }],
      });
      await showDetails(checkId);

      const row = screen.getByTestId("health-check-item");
      expect(
        within(row).getByRole("link", { name: actionName }),
      ).toHaveAttribute("href", href);
      expect(
        within(row).queryByRole("link", { name: item.entity_name }),
      ).not.toBeInTheDocument();
    },
  );

  it.each<{ name: string; checkId: HealthCheckId; item: HealthCheckItem }>([
    {
      name: "an object that passes",
      checkId: "all-users-permissions",
      item: {
        status: "pass",
        entity_type: "group",
        entity_id: 1,
        entity_name: "All Users",
      },
    },
    {
      name: "an object the check has no page for",
      checkId: "encryption-secret-key",
      item: {
        status: "fail",
        entity_type: "database",
        entity_id: 1,
        entity_name: "Warehouse",
      },
    },
  ])("does not link $name", async ({ checkId, item }) => {
    await setup({ checks: [{ ...FAILING_CHECK, id: checkId, items: [item] }] });
    await showDetails(checkId);

    const row = screen.getByTestId("health-check-item");
    expect(within(row).getByText(item.entity_name ?? "")).toBeInTheDocument();
    expect(within(row).queryByRole("link")).not.toBeInTheDocument();
  });

  it.each<{ checkId: HealthCheckId; href: string }>([
    { checkId: "https-site-url", href: "/admin/settings/general" },
    { checkId: "https-redirect", href: "/admin/settings/general" },
    { checkId: "sso-login", href: "/admin/settings/authentication" },
    { checkId: "scim-provisioning", href: "/admin/settings/authentication" },
    { checkId: "mfa-required", href: "/admin/settings/authentication" },
    { checkId: "supported-version", href: "/admin/settings/updates" },
    {
      checkId: "notification-channels",
      href: "/admin/security-center/advisories?open=notifications",
    },
  ])("links $checkId to its settings", async ({ checkId, href }) => {
    await setup({ checks: [{ ...FAILING_CHECK, id: checkId }] });

    expect(screen.getByRole("link", { name: "Open settings" })).toHaveAttribute(
      "href",
      href,
    );
  });

  it("does not link settings for a check fixed outside the UI", async () => {
    await setup({ checks: [FAILING_CHECK] });

    expect(
      screen.queryByRole("link", { name: "Open settings" }),
    ).not.toBeInTheDocument();
  });

  it("links to the docs of the instance version", async () => {
    await setup({ checks: [FAILING_CHECK] });

    expect(screen.getByRole("link", { name: "Read the docs" })).toHaveAttribute(
      "href",
      expect.stringContaining(
        "/docs/v0.59/databases/encrypting-details-at-rest",
      ),
    );
  });

  it("hides the docs link from non-admins on white-label instances", async () => {
    await setup({
      checks: [FAILING_CHECK],
      showMetabaseLinks: false,
      isAdmin: false,
    });

    expect(
      screen.queryByRole("link", { name: "Read the docs" }),
    ).not.toBeInTheDocument();
  });

  it("keeps the docs link for admins on white-label instances", async () => {
    await setup({ checks: [FAILING_CHECK], showMetabaseLinks: false });

    expect(
      screen.getByRole("link", { name: "Read the docs" }),
    ).toBeInTheDocument();
  });

  it("lists every item even when several items name the same object", async () => {
    const createAllUsersItem = (message: string) =>
      createMockHealthCheckItem({
        status: "fail",
        entity_type: "group",
        entity_id: 1,
        entity_name: "All Users",
        message,
      });
    await setup({
      checks: [
        {
          ...FAILING_CHECK,
          id: "all-users-permissions",
          items: [
            createAllUsersItem("Can query Warehouse"),
            createAllUsersItem("Can query Analytics"),
          ],
        },
      ],
    });
    await showDetails("all-users-permissions");

    expect(
      screen
        .getAllByTestId("health-check-item")
        .map((item) => item.textContent),
    ).toEqual([
      "All UsersCan query WarehouseOpen permissions",
      "All UsersCan query AnalyticsOpen permissions",
    ]);
  });

  it("re-checks all checks and shows the returned results", async () => {
    setupRecheckHealthChecksEndpoint([
      {
        ...FAILING_CHECK,
        status: "pass",
        items: [
          createMockHealthCheckItem({ status: "pass", message: "Key is set" }),
        ],
      },
      PASSING_CHECK,
    ]);
    await setup({ checks: [FAILING_CHECK, PASSING_CHECK] });

    await userEvent.click(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    );

    expect(
      await screen.findByText("All health checks pass"),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(
        "path:/api/ee/security-center/health-checks/recheck",
      ),
    ).toHaveLength(1);
  });

  it("shows the background refresh running and picks up its result", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    setupRecheckHealthChecksEndpoint([FAILING_CHECK], { refreshing: true });
    await setup({ checks: [FAILING_CHECK] });

    await userEvent.click(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    );

    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: "sync icon Refresh" }),
      ).toBeDisabled(),
    );
    expect(screen.getByText("0 of 1 health checks pass")).toBeInTheDocument();

    setupHealthChecksEndpoint([PASSING_CHECK]);
    act(() => jest.advanceTimersByTime(REFRESH_POLLING_INTERVAL_MS));

    expect(
      await screen.findByText("All health checks pass"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    ).toBeEnabled();
  });

  it("shows a refresh that is already running when the page opens", async () => {
    await setup({ checks: [FAILING_CHECK], refreshing: true });

    expect(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    ).toBeDisabled();
  });

  it("tracks the refresh click", async () => {
    const track = jest.spyOn(analytics, "trackHealthChecksRefreshClicked");
    setupRecheckHealthChecksEndpoint([FAILING_CHECK]);
    await setup({ checks: [FAILING_CHECK] });

    await userEvent.click(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    );

    expect(track).toHaveBeenCalledTimes(1);
    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: "sync icon Refresh" }),
      ).toBeEnabled(),
    );
  });

  it("shows an error when re-check fails", async () => {
    setupRecheckHealthChecksErrorEndpoint();
    await setup({ checks: [FAILING_CHECK] });

    await userEvent.click(
      screen.getByRole("button", { name: "sync icon Refresh" }),
    );

    expect(
      await screen.findByText(
        "Failed to refresh health checks. Please try again.",
      ),
    ).toBeInTheDocument();
  });

  it("tracks the page view", async () => {
    const track = jest.spyOn(analytics, "trackHealthChecksPageViewed");
    await setup({ checks: [PASSING_CHECK] });

    expect(track).toHaveBeenCalledTimes(1);
  });

  it("shows an error when checks can't be loaded", async () => {
    setupHealthChecksErrorEndpoint();
    renderWithProviders(<Route path="*" element={<HealthChecksPage />} />, {
      withRouter: true,
    });

    await waitForLoaderToBeRemoved();

    expect(screen.getByText("An error occurred")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "sync icon Refresh" }),
    ).not.toBeInTheDocument();
  });

  describe("for a non-admin with the monitoring permission", () => {
    const ALL_USERS_CHECK: HealthCheck = {
      ...FAILING_CHECK,
      id: "all-users-permissions",
      items: [
        {
          status: "fail",
          entity_type: "database",
          entity_id: 3,
          entity_name: "Warehouse",
        },
      ],
    };

    it("shows the checks and who can fix a failing one", async () => {
      await setup({ checks: [FAILING_CHECK], isAdmin: false });

      expect(screen.getByText("Encryption key")).toBeInTheDocument();
      expect(screen.getByText("How an admin can fix this")).toBeInTheDocument();
      expect(screen.queryByText("How to fix")).not.toBeInTheDocument();
      expect(screen.getByText("Set the encryption key.")).toBeInTheDocument();
    });

    it("hides Refresh and the links to admin settings", async () => {
      await setup({
        checks: [{ ...FAILING_CHECK, id: "https-site-url" }],
        isAdmin: false,
      });

      expect(
        screen.queryByRole("button", { name: "sync icon Refresh" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "Open settings" }),
      ).not.toBeInTheDocument();
    });

    it("hides the links on the items of a check", async () => {
      await setup({ checks: [ALL_USERS_CHECK], isAdmin: false });
      await showDetails("all-users-permissions");

      const row = screen.getByTestId("health-check-item");
      expect(within(row).getByText("Warehouse")).toBeInTheDocument();
      expect(within(row).queryByRole("link")).not.toBeInTheDocument();
    });
  });
});
