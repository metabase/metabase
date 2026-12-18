import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupHttpActionsEndpoints } from "__support__/server-mocks";
import { screen, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { HttpAction } from "metabase-types/api";
import {
  MOCK_HTTP_SERVICE_ENTITY_ID,
  createMockHttpAction,
  createMockHttpService,
} from "metabase-types/api/mocks";

import {
  type SetupHttpActionPageOpts,
  setupHttpActionPage,
} from "./tests/setup";

const CRM_SERVICE = createMockHttpService({
  id: 1,
  request: {
    url: "{{variables.crm_base_url}}/api",
    headers: { Authorization: "Bearer {{secrets.crm_api_token}}" },
  },
  response: { error_message: "errors[0].message" },
});

const REQUEST_DISCOUNT = createMockHttpAction({
  id: 1,
  name: "requestDiscount",
  http_action: {
    service: MOCK_HTTP_SERVICE_ENTITY_ID,
    parameters: [
      { slug: "deal_id", type: "integer", required: true },
      { slug: "legacy", type: "string" },
    ],
    request: {
      method: "POST",
      path: "/deals/{{params.deal_id}}",
      headers: { "X-Source": "metabase" },
      body: { type: "json", content: { source: "metabase" } },
    },
    response: {
      result: { request_id: { path: "data.id", type: "string" } },
    },
  },
  template_names: {
    params: ["deal_id"],
    secrets: ["crm_api_token"],
    variables: ["crm_base_url"],
  },
});

type SetupOpts = Partial<SetupHttpActionPageOpts> & {
  action?: HttpAction;
};

function setup({
  action = REQUEST_DISCOUNT,
  initialRoute = `/data-studio/actions/${action.id}`,
  services = [CRM_SERVICE],
  ...opts
}: SetupOpts = {}) {
  setupHttpActionsEndpoints([action]);
  return setupHttpActionPage({ initialRoute, services, ...opts });
}

function getRegion(name: string) {
  return screen.getByRole("region", { name });
}

describe("HttpActionPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("reads the action once", async () => {
    setup();

    expect(
      await screen.findByRole("region", { name: "Request" }),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/action/1")).toHaveLength(1);
  });

  describe("definition", () => {
    it("shows the action's description", async () => {
      setup({
        action: createMockHttpAction({
          ...REQUEST_DISCOUNT,
          description: "Asks the CRM for a discount on a deal",
        }),
      });

      const description = await screen.findByRole("region", {
        name: "Description",
      });
      expect(
        within(description).getByText("Asks the CRM for a discount on a deal"),
      ).toBeInTheDocument();
    });

    it("says what the action doesn't set, with the service's timeout", async () => {
      setup({
        action: createMockHttpAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            service: MOCK_HTTP_SERVICE_ENTITY_ID,
            request: { method: "GET" },
          },
        }),
        services: [
          createMockHttpService({
            ...CRM_SERVICE,
            request: { ...CRM_SERVICE.request, timeout_ms: 8000 },
          }),
        ],
      });

      expect(
        await within(
          await screen.findByRole("region", { name: "Request" }),
        ).findByText("No path"),
      ).toBeInTheDocument();
      expect(
        within(getRegion("Query parameters")).getByText("No query parameters"),
      ).toBeInTheDocument();
      expect(
        within(getRegion("Headers")).getByText("No headers of its own"),
      ).toBeInTheDocument();
      expect(
        within(getRegion("Body")).getByText("A GET request can't have a body."),
      ).toBeInTheDocument();
      const timeout = getRegion("Timeout");
      expect(within(timeout).getByText("8s")).toBeInTheDocument();
      expect(within(timeout).getByText("From the service")).toBeInTheDocument();
    });

    it("links the service's Secrets and Variables tabs, where their values are set", async () => {
      setup();

      const secrets = await screen.findByRole("region", { name: "Secrets" });
      const variables = getRegion("Variables");
      expect(
        within(secrets).getByRole("link", { name: "its Secrets tab" }),
      ).toHaveAttribute("href", "/data-studio/services/1/secrets");
      expect(
        within(variables).getByRole("link", { name: "its Variables tab" }),
      ).toHaveAttribute("href", "/data-studio/services/1/variables");
      expect(within(secrets).getByText("crm_api_token")).toBeInTheDocument();
      expect(await within(secrets).findByText("Not set")).toBeInTheDocument();
      expect(within(variables).getByText("crm_base_url")).toBeInTheDocument();
    });

    it("says a variable that isn't set uses the default its service lists", async () => {
      setup({
        services: [
          createMockHttpService({
            ...CRM_SERVICE,
            variables: [
              { name: "crm_base_url", default: "https://crm.acme.com" },
            ],
          }),
        ],
      });

      const variables = await screen.findByRole("region", {
        name: "Variables",
      });
      expect(
        await within(variables).findByText("Default in use"),
      ).toBeInTheDocument();
    });

    it("shows its service, the service's URL before the path, and the service's headers", async () => {
      setup();

      const service = await screen.findByRole("region", { name: "Service" });
      expect(
        within(service).getByRole("link", { name: "CRM" }),
      ).toHaveAttribute("href", "/data-studio/services/1");
      const request = getRegion("Request");
      expect(
        within(request).getByText("{{variables.crm_base_url}}/api"),
      ).toBeInTheDocument();
      expect(within(request).getByText("From the service")).toBeInTheDocument();
      expect(
        within(request).getByText("/deals/{{params.deal_id}}"),
      ).toBeInTheDocument();
      const headers = getRegion("Headers");
      expect(within(headers).getByText("Authorization")).toBeInTheDocument();
      expect(
        within(headers).getByText("Bearer {{secrets.crm_api_token}}"),
      ).toBeInTheDocument();
      expect(within(headers).getByText("From the service")).toBeInTheDocument();
    });

    it("marks a service header that a header of the action's replaces", async () => {
      setup({
        action: createMockHttpAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            request: {
              ...REQUEST_DISCOUNT.http_action.request,
              headers: { authorization: "Bearer {{secrets.other_token}}" },
            },
          },
          template_names: {
            params: ["deal_id"],
            secrets: ["other_token"],
            variables: ["crm_base_url"],
          },
        }),
      });

      const headers = await screen.findByRole("region", { name: "Headers" });
      expect(
        within(headers).getByText("Replaced by the action's"),
      ).toBeInTheDocument();
      expect(
        within(headers).queryByText("From the service"),
      ).not.toBeInTheDocument();
      expect(
        within(getRegion("Secrets")).getByText("other_token"),
      ).toBeInTheDocument();
    });

    it("says when the action's service is missing", async () => {
      setup({ services: [] });

      expect(
        await screen.findByText(/This action's service is missing/),
      ).toBeInTheDocument();
      const request = getRegion("Request");
      expect(
        within(request).getByText("/deals/{{params.deal_id}}"),
      ).toBeInTheDocument();
      expect(
        within(request).queryByText("From the service"),
      ).not.toBeInTheDocument();
    });
  });

  describe("dependencies", () => {
    it("shows the action in the dependency graph on its Dependencies tab", async () => {
      const { router } = setup({ hasDependencies: true });

      await userEvent.click(
        await screen.findByRole("tab", { name: "Dependencies" }),
      );

      expect(router?.location.pathname).toBe(
        "/data-studio/actions/1/dependencies",
      );
      expect(await screen.findByTestId("dependency-graph")).toHaveTextContent(
        "The graph of action 1 at /data-studio/actions/1/dependencies",
      );
    });

    it("has no Dependencies tab without the dependencies feature, and opens the Definition tab at its URL", async () => {
      const { router } = setup({
        initialRoute: "/data-studio/actions/1/dependencies",
      });

      expect(
        await screen.findByRole("region", { name: "Request" }),
      ).toBeInTheDocument();
      expect(router?.location.pathname).toBe("/data-studio/actions/1");
      expect(
        screen.queryByRole("tab", { name: "Dependencies" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("archive", () => {
    it("shows an archived action with a banner, and the repository's", async () => {
      setup({
        action: createMockHttpAction({ ...REQUEST_DISCOUNT, archived: true }),
      });

      expect(
        await screen.findByText("This HTTP action is archived"),
      ).toBeInTheDocument();
      expect(
        screen.getByText("Apps can't run it until it's restored."),
      ).toBeInTheDocument();
      expect(
        screen.getByText(
          "This HTTP action is defined in the synced repository. Change it there.",
        ),
      ).toBeInTheDocument();
    });
  });
});
