import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupSettingsEndpoints } from "__support__/server-mocks";
import { screen, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { HttpService } from "metabase-types/api";
import {
  createMockHttpService,
  createMockSettingDefinition,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  setupDependencyGraphStub,
  setupServiceRoutes,
} from "../HttpActionPage/tests/setup";

const CRM_SERVICE = createMockHttpService({ id: 1 });

const SLACK_SERVICE = createMockHttpService({
  id: 2,
  entity_id: CRM_SERVICE.entity_id,
  name: "Slack",
  builtin: "slack",
});

const NO_JWT_SECRET_MESSAGE =
  "Sending the user's identity requires the JWT SSO secret, which isn't set.";

type SetupOpts = {
  initialRoute: string;
  services?: HttpService[];
  /** Whether the JWT SSO secret, which signs the user's identity, is set. */
  isJwtSecretSet?: boolean;
};

/** Renders the services routes at `initialRoute`. */
function setup({
  initialRoute,
  services = [CRM_SERVICE, SLACK_SERVICE],
  isJwtSecretSet = true,
}: SetupOpts) {
  setupSettingsEndpoints([
    createMockSettingDefinition({
      key: "jwt-shared-secret",
      value: isJwtSecretSet ? "**********cret" : null,
    }),
  ]);
  return setupServiceRoutes({
    initialRoute,
    services,
    settings: {
      "token-features": createMockTokenFeatures({ sso_jwt: true }),
    },
  });
}

const getHeader = () => screen.getByTestId("http-service-header");

const getTabNames = () =>
  within(getHeader())
    .getAllByRole("tab")
    .map((tab) => tab.textContent);

const getRegion = (name: string) => screen.getByRole("region", { name });

/** Waits for the Definition tab, whose URL section every service has. */
const findUrlRegion = () => screen.findByRole("region", { name: "URL" });

describe("HttpServicePage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows each part of its saved definition", async () => {
    setup({
      initialRoute: "/data-studio/services/1",
      services: [
        createMockHttpService({
          id: 1,
          description: "The CRM",
          request: {
            url: "https://crm.acme.com",
            headers: { Accept: "application/json" },
            timeout_ms: 5000,
          },
          secrets: [
            {
              name: "crm_api_token",
              description: "The API token",
              allowed_hosts: ["https://crm.acme.com"],
            },
          ],
          variables: [{ name: "region", default: "eu" }],
          response: {
            success_status: [200],
            error_message: "error.message",
            result: { id: "string" },
            failure_when: [{ path: "ok", equals: false }],
            cache: { ttl_seconds: 60 },
          },
        }),
      ],
    });

    expect(
      within(await findUrlRegion()).getByText("https://crm.acme.com"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Description")).getByText("The CRM"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Headers")).getByText("Accept"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Headers")).getByText("application/json"),
    ).toBeInTheDocument();
    expect(within(getRegion("Timeout")).getByText("5s")).toBeInTheDocument();
    expect(
      within(getRegion("Timeout")).queryByText("Default"),
    ).not.toBeInTheDocument();
    const secret = within(getRegion("Secrets")).getByRole("region", {
      name: "crm_api_token",
    });
    expect(within(secret).getByText("The API token")).toBeInTheDocument();
    expect(
      within(secret).getByText("https://crm.acme.com"),
    ).toBeInTheDocument();
    const variable = within(getRegion("Variables")).getByRole("region", {
      name: "region",
    });
    expect(within(variable).getByText("No description")).toBeInTheDocument();
    expect(within(variable).getByText("eu")).toBeInTheDocument();
    expect(variable).toHaveTextContent("Default: eu");
    expect(
      within(getRegion("Success statuses")).getByText("200"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Error message")).getByText("error.message"),
    ).toBeInTheDocument();
    expect(within(getRegion("Result")).getByText("id")).toBeInTheDocument();
    expect(within(getRegion("Result")).getByText("String")).toBeInTheDocument();
    expect(
      within(getRegion("Failure when")).getByText("ok equals false"),
    ).toBeInTheDocument();
    expect(within(getRegion("Cache")).getByText("1m")).toBeInTheDocument();
  });

  it("says what it doesn't set", async () => {
    setup({
      initialRoute: "/data-studio/services/1",
      services: [
        createMockHttpService({
          id: 1,
          request: { url: "https://crm.acme.com" },
          secrets: [],
          variables: [],
        }),
      ],
    });

    await findUrlRegion();
    expect(
      within(getRegion("Description")).getByText("No description"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Headers")).getByText("No headers"),
    ).toBeInTheDocument();
    expect(within(getRegion("Timeout")).getByText("10s")).toBeInTheDocument();
    expect(
      within(getRegion("Timeout")).getByText("Default"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Secrets")).getByText("No secret details"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Variables")).getByText("No variable details"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Success statuses")).getByText("Any 2xx"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Error message")).getByText("No path"),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Result")).getByText(
        "No result fields. The app gets an empty result.",
      ),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Failure when")).getByText(
        "No conditions. Only the status decides.",
      ),
    ).toBeInTheDocument();
    expect(
      within(getRegion("Cache")).getByText("Doesn't cache"),
    ).toBeInTheDocument();
  });

  it("has breadcrumbs from Services to the service", async () => {
    setup({ initialRoute: "/data-studio/services/1" });

    await findUrlRegion();
    const breadcrumbs = within(getHeader()).getByTestId(
      "data-studio-breadcrumbs",
    );
    expect(
      within(breadcrumbs)
        .getAllByRole("link")
        .map((link) => link.textContent),
    ).toEqual(["Services"]);
    expect(breadcrumbs).toHaveTextContent(/^ServicesCRM$/);
  });

  it.each([
    {
      serviceId: 1,
      title: "Synced service",
      text: "It's defined in the synced repository and can only be changed there.",
    },
    {
      serviceId: 2,
      title: "Built-in service",
      text: "It ships with Metabase and can't be changed.",
    },
  ])(
    "says where a service comes from: $title",
    async ({ serviceId, title, text }) => {
      setup({ initialRoute: `/data-studio/services/${serviceId}` });

      expect(await screen.findByText(title)).toBeInTheDocument();
      expect(screen.getByText(text)).toBeInTheDocument();
    },
  );

  it("shows why it needs setup", async () => {
    const reasons = [
      "These secrets aren't set: crm_api_token.",
      NO_JWT_SECRET_MESSAGE,
    ];
    setup({
      initialRoute: "/data-studio/services/1",
      services: [
        createMockHttpService({
          id: 1,
          status: "needs-setup",
          status_reasons: reasons,
        }),
      ],
    });

    await findUrlRegion();
    await userEvent.hover(within(getHeader()).getByText("Needs setup"));

    const tooltip = await screen.findByRole("tooltip");
    reasons.forEach((reason) =>
      expect(within(tooltip).getByText(reason)).toBeInTheDocument(),
    );
  });

  describe("identity", () => {
    const SIGNING_SERVICE = createMockHttpService({
      id: 1,
      request: { url: "https://crm.acme.com", sign_identity: true },
    });

    it("says what keeps a service that sends the identity from signing it, and links to the JWT SSO settings", async () => {
      setup({
        initialRoute: "/data-studio/services/1",
        services: [SIGNING_SERVICE],
        isJwtSecretSet: false,
      });

      const identity = await screen.findByRole("region", { name: "Identity" });
      expect(
        within(identity).getByText("Sends the user's identity"),
      ).toBeInTheDocument();
      expect(
        await within(identity).findByText(NO_JWT_SECRET_MESSAGE),
      ).toBeInTheDocument();
      expect(
        within(identity).getByRole("link", { name: "JWT SSO settings" }),
      ).toHaveAttribute("href", "/admin/settings/authentication/jwt");
      expect(
        within(identity).getByText(/Any service that holds the JWT SSO secret/),
      ).toBeInTheDocument();
    });

    it("says nothing of JWT SSO for a service that doesn't send the identity, and doesn't read the settings", async () => {
      setup({ initialRoute: "/data-studio/services/1", isJwtSecretSet: false });

      const identity = await screen.findByRole("region", { name: "Identity" });
      expect(
        within(identity).getByText("Doesn't send the user's identity"),
      ).toBeInTheDocument();
      expect(screen.queryByText(NO_JWT_SECRET_MESSAGE)).not.toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: "JWT SSO settings" }),
      ).not.toBeInTheDocument();
      expect(fetchMock.callHistory.called("settings-list")).toBe(false);
    });
  });

  describe("dependencies", () => {
    it("shows the service in the dependency graph on its Dependencies tab", async () => {
      setupDependencyGraphStub();
      const { router } = setup({ initialRoute: "/data-studio/services/1" });

      await findUrlRegion();
      await userEvent.click(
        within(getHeader()).getByRole("tab", { name: "Dependencies" }),
      );

      expect(router?.location.pathname).toBe(
        "/data-studio/services/1/dependencies",
      );
      expect(await screen.findByTestId("dependency-graph")).toHaveTextContent(
        "The graph of http-action-service 1 at /data-studio/services/1/dependencies",
      );
    });

    it("has no Dependencies tab without the dependencies feature, and opens the Definition tab at its URL", async () => {
      const { router } = setup({
        initialRoute: "/data-studio/services/1/dependencies",
      });

      expect(await findUrlRegion()).toBeInTheDocument();
      expect(router?.location.pathname).toBe("/data-studio/services/1");
      expect(getTabNames()).toEqual(["Definition", "Secrets", "Variables"]);
    });
  });
});
