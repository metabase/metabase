import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getRouteRequestBodies,
  setupHttpActionsEndpoints,
  setupTestActionEndpoint,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { HttpAction, HttpActionResponse } from "metabase-types/api";
import {
  MOCK_HTTP_SERVICE_ENTITY_ID,
  createMockActionTestResult,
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

async function sendTest() {
  await userEvent.type(
    await screen.findByRole("textbox", { name: /Deal/ }),
    "5",
  );
  await userEvent.click(screen.getByRole("button", { name: /Send/ }));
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

    it("shows the saved definition as values, and a JSON body in a read-only code editor", async () => {
      setup();

      const request = await screen.findByRole("region", { name: "Request" });
      expect(within(request).getByText("POST")).toBeInTheDocument();
      expect(
        within(request).getByText("/deals/{{params.deal_id}}"),
      ).toBeInTheDocument();
      expect(within(getRegion("Body")).getByText("JSON")).toBeInTheDocument();
      const jsonBody = await screen.findByLabelText("JSON body");
      expect(jsonBody).toHaveTextContent('"source": "metabase"');
      expect(screen.getAllByRole("textbox")).toEqual([jsonBody]);
      expect(jsonBody).toBeDisabled();
      expect(screen.queryByRole("combobox")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Parameters" }));
      const dealId = await screen.findByRole("region", { name: "Deal Id" });
      expect(within(dealId).getByText("Required")).toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      expect(
        await screen.findByRole("region", { name: "Result" }),
      ).toBeInTheDocument();
    });

    it("shows the query parameters, headers, form body, timeout and result fields it sets", async () => {
      setup({
        action: createMockHttpAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            parameters: [
              ...(REQUEST_DISCOUNT.http_action.parameters ?? []),
              { slug: "source", type: "string" },
              { slug: "note", type: "string" },
            ],
            request: {
              ...REQUEST_DISCOUNT.http_action.request,
              query: { source: "{{params.source}}" },
              body: { type: "form", content: { note: "{{params.note}}" } },
              timeout_ms: 5000,
            },
            response: {
              result: {
                ok: { path: "ok", type: "boolean" },
                request_id: { path: "data.id", type: "string" },
              },
            },
          },
        }),
      });

      const query = await screen.findByRole("region", {
        name: "Query parameters",
      });
      expect(within(query).getByText("source")).toBeInTheDocument();
      expect(within(query).getByText("{{params.source}}")).toBeInTheDocument();
      const headers = getRegion("Headers");
      expect(within(headers).getByText("X-Source")).toBeInTheDocument();
      expect(within(headers).getByText("metabase")).toBeInTheDocument();
      expect(
        within(headers).queryByText("No headers of its own"),
      ).not.toBeInTheDocument();
      const body = getRegion("Body");
      expect(within(body).getByText("Form")).toBeInTheDocument();
      expect(within(body).getByText("note")).toBeInTheDocument();
      expect(within(body).getByText("{{params.note}}")).toBeInTheDocument();
      const timeout = getRegion("Timeout");
      expect(within(timeout).getByText("5s")).toBeInTheDocument();
      expect(
        within(timeout).queryByText("From the service"),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Response" }));
      const result = await screen.findByRole("region", { name: "Result" });
      expect(within(result).getByText("request_id")).toBeInTheDocument();
      expect(within(result).getByText("data.id")).toBeInTheDocument();
      expect(within(result).getByText("String")).toBeInTheDocument();
      // a path that is the field's name isn't shown again
      expect(within(result).getAllByText("ok")).toHaveLength(1);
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

  describe("parameters", () => {
    it("shows every parameter as a card of its fields, and links the request on the Definition tab", async () => {
      const { router } = setup({
        initialRoute: "/data-studio/actions/1/parameters",
      });

      const dealId = await screen.findByRole("region", { name: "Deal Id" });
      for (const text of [
        "{{params.deal_id}}",
        "Integer",
        "No description",
        "Required",
        "No default",
        "No minimum",
        "No maximum",
      ]) {
        expect(within(dealId).getByText(text)).toBeInTheDocument();
      }
      expect(within(dealId).queryByText("Not used")).not.toBeInTheDocument();
      const legacy = getRegion("Legacy");
      expect(within(legacy).getByText("Not used")).toBeInTheDocument();
      expect(within(legacy).getByText("Optional")).toBeInTheDocument();
      expect(
        within(legacy).getByText("Maximum length: 65536"),
      ).toBeInTheDocument();
      expect(within(legacy).getByText("Default")).toBeInTheDocument();

      await userEvent.click(
        within(getRegion("Parameters")).getByRole("link", {
          name: "the request",
        }),
      );
      expect(
        await screen.findByRole("region", { name: "Request" }),
      ).toBeInTheDocument();
      expect(router?.location.pathname).toBe("/data-studio/actions/1");
    });

    it("shows an enum's values and the defaults and visibility set", async () => {
      setup({
        initialRoute: "/data-studio/actions/1/parameters",
        action: createMockHttpAction({
          ...REQUEST_DISCOUNT,
          http_action: {
            ...REQUEST_DISCOUNT.http_action,
            parameters: [
              {
                slug: "stage",
                type: "enum",
                values: ["open", "won"],
                default: "open",
                hidden: true,
                description: "The deal's stage",
              },
            ],
          },
        }),
      });

      const stage = await screen.findByRole("region", { name: "Stage" });
      for (const text of [
        "Enum",
        "The deal's stage",
        "Hidden",
        "Values: open, won",
        "Default: open",
      ]) {
        expect(within(stage).getByText(text)).toBeInTheDocument();
      }
    });
  });

  describe("response", () => {
    it.each([
      {
        response: { error_message: "errors[0].message" },
        region: "Error message",
        text: "errors[0].message",
      },
      {
        response: { success_status: [200, 201] },
        region: "Success statuses",
        text: "200, 201",
      },
      {
        response: {
          result: {
            stage: { type: "enum", path: "deal.stage", values: ["open"] },
          },
        },
        region: "Result",
        text: "Enum: open",
      },
    ] satisfies {
      response: HttpActionResponse;
      region: string;
      text: string;
    }[])(
      "shows the service's $region while the action has none of its own, as from the service",
      async ({ response, region, text }) => {
        setup({
          initialRoute: "/data-studio/actions/1/response",
          action: createMockHttpAction({
            ...REQUEST_DISCOUNT,
            http_action: { ...REQUEST_DISCOUNT.http_action, response: {} },
          }),
          services: [createMockHttpService({ ...CRM_SERVICE, response })],
        });

        const element = await screen.findByRole("region", { name: region });
        expect(within(element).getByText(text)).toBeInTheDocument();
        expect(
          within(element).getByText("From the service"),
        ).toBeInTheDocument();
      },
    );
  });

  describe("test", () => {
    it("runs the saved action from the Test tab", async () => {
      setupTestActionEndpoint(createMockActionTestResult());
      setup({ initialRoute: "/data-studio/actions/1/test" });

      await sendTest();

      await waitFor(() =>
        expect(getRouteRequestBodies("action-test")).toEqual([
          { action_id: REQUEST_DISCOUNT.id, parameters: { deal_id: 5 } },
        ]),
      );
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
