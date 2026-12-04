import { JWT_SHARED_SECRET } from "e2e/support/helpers/e2e-jwt-helpers";
import type {
  DataApp,
  HttpAction,
  HttpProviderAction,
  HttpRequestAction,
} from "metabase-types/api";

const { H } = cy;

const APP_SLUG = "discounts";
const APP_NAME = "Discounts";

const ECHO_TYPES_ENTITY_ID = "o727Wyi5yly-_i6LKk5HH";
const NESTED_ERROR_ENTITY_ID = "XfiL4uTab9hy5S9EXXnkm";

const TAG_DEAL_NAME = "tagDeal";
const TAG_DEAL_URL = "{{env.crm_base_url}}/echo/deals/{{params.deal_id}}";
const TAG_DEAL_AUTHORIZATION = "Bearer {{secrets.crm_api_token}}";
const TAG_DEAL_BODY =
  '{"contact_ids": "{{params.contact_ids}}", "source": "data-studio"}';

const SLACK_ACTION_NAME = "postDeployNote";
const SLACK_ECHO_URL = `${H.HTTP_ACTIONS_TEST_BACKEND_URL}/echo`;
const SLACK_RESOLVED_URL = "{{env.slack_echo_url}}/chat.postMessage";

describe("scenarios > data studio > HTTP actions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("bleeding-edge");
    cy.task("startHttpActionsTestBackend", {
      jwtSharedSecret: JWT_SHARED_SECRET,
    });

    cy.intercept("POST", "/api/action").as("createAction");
    cy.intercept("PUT", "/api/action/*").as("updateAction");
    cy.intercept("DELETE", "/api/action/*").as("deleteAction");
    cy.intercept("POST", "/api/action/test").as("testAction");
    cy.intercept("PUT", "/api/ee/apps/*/allowed-actions").as(
      "setAllowedActions",
    );
  });

  afterEach(() => {
    cy.task("stopHttpActionsTestBackend");
  });

  it("sets a variable and a secret, then creates, tests and saves an HTTP request action", () => {
    cy.log("set the CRM's URL and token on this instance");
    cy.visit("/data-studio/http-actions/variables");
    cy.findByRole("button", { name: /New variable/ }).click();
    H.modal().within(() => {
      cy.findByLabelText("Name").type("crm_base_url");
      cy.findByLabelText("Value").type(H.HTTP_ACTIONS_TEST_BACKEND_URL);
      cy.findByRole("button", { name: "Create" }).click();
    });
    cy.findByRole("row", { name: /crm_base_url/ })
      .should("contain", H.HTTP_ACTIONS_TEST_BACKEND_URL)
      .and("contain", "Set");

    cy.findByRole("tab", { name: "Secrets" }).click();
    cy.findByRole("button", { name: /New secret/ }).click();
    H.modal().within(() => {
      cy.findByLabelText("Name").type("crm_api_token");
      cy.findByLabelText("Value").type(H.HTTP_ACTIONS_CRM_API_TOKEN);
      cy.findByLabelText("Allowed origins").type(
        H.HTTP_ACTIONS_TEST_BACKEND_URL,
      );
      cy.findByRole("button", { name: "Create" }).click();
    });
    cy.findByRole("row", { name: /crm_api_token/ })
      .should("contain", H.HTTP_ACTIONS_TEST_BACKEND_URL)
      .and("contain", "Set");

    cy.log("define a request that uses them");
    cy.findByRole("tab", { name: "Actions" }).click();
    cy.findByTestId("http-actions-page")
      .findByRole("button", { name: /New/ })
      .click();
    H.popover()
      .findByRole("menuitem", { name: /From scratch/ })
      .click();
    cy.findByTestId("http-action-header")
      .findByPlaceholderText("Name")
      .type(TAG_DEAL_NAME)
      .blur();
    cy.findByLabelText("Method").click();
    pickOption("PUT");
    cy.findByLabelText("URL")
      .type(TAG_DEAL_URL, { parseSpecialCharSequences: false })
      .blur();
    cy.findByRole("region", { name: "Headers" }).within(() => {
      cy.findByRole("button", { name: /Add header/ }).click();
      cy.findByLabelText("Header name").type("Authorization");
      cy.findByLabelText("Header value")
        .type(TAG_DEAL_AUTHORIZATION, { parseSpecialCharSequences: false })
        .blur();
    });
    pasteIntoCodeEditor("JSON body", TAG_DEAL_BODY);
    cy.findByRole("region", { name: "Secrets" }).within(() => {
      cy.findByRole("button", { name: /crm_api_token/ }).click();
      cy.findByRole("listitem", { name: "crm_api_token" }).should(
        "contain",
        "Set",
      );
    });
    cy.findByRole("region", { name: "Variables" }).within(() => {
      cy.findByRole("button", { name: /crm_base_url/ }).click();
      cy.findByRole("listitem", { name: "crm_base_url" }).should(
        "contain",
        "Set",
      );
    });

    cy.log("make the body's placeholder a list of integers with a default");
    cy.findByRole("tab", { name: "Parameters" }).click();
    cy.findByRole("list", { name: "Parameters" }).within(() => {
      cy.findByRole("listitem", { name: "deal_id" }).should("be.visible");
      cy.findByRole("listitem", { name: "contact_ids" }).click();
    });
    cy.findByTestId("http-parameter-details").findByLabelText("Type").click();
    pickOption("List");
    cy.findByTestId("http-parameter-details")
      .findByLabelText("Item type")
      .click();
    pickOption("Integer");
    cy.findByTestId("http-parameter-details")
      .findByLabelText("Default")
      .type("7{enter}");
    cy.findByRole("listitem", { name: "contact_ids" }).should(
      "contain",
      "List",
    );

    cy.log("give the app one field of the response");
    cy.findByRole("tab", { name: "Response" }).click();
    cy.findByRole("region", { name: "Result" }).within(() => {
      cy.findByRole("button", { name: /Add field/ }).click();
      cy.findByLabelText("Field name").type("deal_path");
      cy.findByLabelText("Field path").type("path");
    });

    cy.log("test it before it's saved");
    cy.findByRole("tab", { name: "Test" }).click();
    cy.findByTestId("http-action-test-panel").within(() => {
      cy.findByLabelText(/Deal/).type("42");
      cy.findByLabelText(/Contact/).type("12{enter}");
      cy.findByRole("button", { name: /Send/ }).click();
    });
    cy.wait("@testAction");
    cy.findByRole("region", { name: "Request" })
      .should("contain", `PUT ${H.HTTP_ACTIONS_TEST_BACKEND_URL}/echo/deals/42`)
      .and("contain", "Bearer ***")
      .and("not.contain", H.HTTP_ACTIONS_CRM_API_TOKEN);
    cy.findByRole("region", { name: "Raw response" })
      .should("not.contain", H.HTTP_ACTIONS_CRM_API_TOKEN)
      .findByText("200")
      .scrollIntoView()
      .should("be.visible");
    cy.findByRole("region", { name: "What the app gets" })
      .findByTestId("http-action-test-body")
      .should("contain", '"deal_path": "/echo/deals/42"');

    cy.log("the CRM got the token and the list as a JSON array");
    H.getHttpActionsTestBackendRequests().then((requests) => {
      const calls = requests.filter(({ path }) => path === "/echo/deals/42");
      expect(calls).to.have.length(1);
      const [call] = calls;
      expect(call.method).to.eq("PUT");
      expect(call.headers.authorization).to.eq(
        `Bearer ${H.HTTP_ACTIONS_CRM_API_TOKEN}`,
      );
      expect(JSON.parse(call.body)).to.deep.eq({
        contact_ids: [7, 12],
        source: "data-studio",
      });
    });

    cy.log("save it");
    cy.findByTestId("http-action-header")
      .findByRole("button", { name: "Save" })
      .click();
    cy.wait("@createAction")
      .its("response.body.id")
      .then((actionId: number) => {
        cy.location("pathname").should(
          "eq",
          `/data-studio/http-actions/${actionId}/test`,
        );
        cy.request<HttpRequestAction>(`/api/action/${actionId}`)
          .its("body")
          .then(({ http_action }) => {
            const {
              request,
              parameters = [],
              secrets,
              env,
              response,
            } = http_action;
            expect(request).to.deep.include({
              method: "PUT",
              url: TAG_DEAL_URL,
              headers: { Authorization: TAG_DEAL_AUTHORIZATION },
              body: {
                type: "json",
                content: {
                  contact_ids: "{{params.contact_ids}}",
                  source: "data-studio",
                },
              },
            });
            expect(
              parameters.find(({ slug }) => slug === "contact_ids"),
            ).to.deep.include({
              type: "list",
              items: { type: "integer" },
              default: [7],
            });
            expect(secrets).to.deep.eq(["crm_api_token"]);
            expect(env).to.deep.eq(["crm_base_url"]);
            expect(response?.result?.deal_path).to.deep.include({
              path: "path",
              type: "string",
            });
          });
      });

    cy.log("the list shows it, and reopening it shows what was saved");
    H.DataStudio.breadcrumbs()
      .findByRole("link", { name: "HTTP actions" })
      .click();
    cy.findByRole("row", { name: new RegExp(TAG_DEAL_NAME) })
      .should("contain", "HTTP request")
      .and("contain", "PUT {{env.crm_base_url}}")
      .and("contain", "OK")
      .click();
    cy.findByLabelText("Method").should("have.value", "PUT");
    cy.findByLabelText("URL").should("have.value", TAG_DEAL_URL);
    cy.findByRole("region", { name: "Headers" }).within(() => {
      cy.findByLabelText("Header name").should("have.value", "Authorization");
      cy.findByLabelText("Header value").should(
        "have.value",
        TAG_DEAL_AUTHORIZATION,
      );
    });
    cy.findByRole("textbox", { name: "JSON body" }).should(
      "contain",
      '"contact_ids": "{{params.contact_ids}}"',
    );
    cy.findByRole("tab", { name: "Parameters" }).click();
    cy.findByRole("listitem", { name: "contact_ids" }).should(
      "contain",
      "List",
    );
  });

  it("creates an action from a template, narrows it, tests it, saves it and detaches it", () => {
    cy.request("POST", "/api/http-request/env", {
      name: "slack_echo_url",
      value: SLACK_ECHO_URL,
    });

    cy.log("start from Slack's Post a message");
    cy.visit("/data-studio/http-actions");
    cy.findByTestId("http-actions-page")
      .findByRole("button", { name: /New/ })
      .click();
    H.popover()
      .findByRole("menuitem", { name: /From template/ })
      .click();
    H.modal().within(() => {
      cy.findByRole("tab", { name: /Slack/ }).click();
      cy.findByRole("link", { name: /Post a message/ }).click();
    });
    cy.findByTestId("http-action-header")
      .findByPlaceholderText("Name")
      .type(SLACK_ACTION_NAME)
      .blur();
    cy.findByRole("textbox", { name: "Channel ID" })
      .type(H.HTTP_ACTIONS_SLACK_CHANNEL)
      .blur();

    cy.log("send the bot token, and the request, to the test backend");
    cy.findByRole("region", { name: "Secret bindings" })
      .findByRole("button", { name: "Create secret" })
      .click();
    H.modal().within(() => {
      cy.findByLabelText("Name").should("have.value", "slack_bot_token");
      cy.findByLabelText("Allowed origins")
        .should("have.value", "https://slack.com")
        .clear()
        .type(H.HTTP_ACTIONS_TEST_BACKEND_URL);
      cy.findByLabelText("Value").type(H.HTTP_ACTIONS_SLACK_BOT_TOKEN);
      cy.findByRole("button", { name: "Create" }).click();
    });
    cy.findByRole("region", { name: "Secret bindings" })
      .should("contain", "Set")
      .and("not.contain", "Not set");
    cy.findByRole("region", { name: "Variable bindings" }).within(() => {
      cy.findByRole("button", { name: "Use another variable" }).click();
      cy.findByLabelText("Slack API URL").click();
    });
    pickOption("slack_echo_url");
    cy.findByRole("region", { name: "Variable bindings" }).within(() => {
      cy.findByRole("button", { name: "Done" }).click();
      cy.findByText("127.0.0.1:4600/echo").should("be.visible");
    });

    cy.log("narrow the text, which the template lets be longer");
    cy.findByRole("region", { name: "Text" }).within(() => {
      cy.findByRole("textbox", { name: "Maximum length" }).type("100");
      cy.findByText("Template: 40000").should("be.visible");
    });
    cy.findByRole("region", { name: "Resolved request" }).within(() => {
      cy.findByLabelText("URL").should("have.value", SLACK_RESOLVED_URL);
      cy.findByRole("listitem", { name: "slack_echo_url" }).should(
        "contain",
        "Set",
      );
      cy.findByRole("textbox", { name: "JSON body" }).should(
        "contain",
        `"channel": "${H.HTTP_ACTIONS_SLACK_CHANNEL}"`,
      );
    });

    cy.log("test it");
    cy.findByRole("tab", { name: "Test" }).click();
    cy.findByTestId("http-action-test-panel").within(() => {
      cy.findByLabelText(/^Text/).type("Deploy finished");
      cy.findByRole("button", { name: /Send/ }).click();
    });
    cy.wait("@testAction");
    cy.findByRole("region", { name: "Request" })
      .should("contain", `POST ${SLACK_ECHO_URL}/chat.postMessage`)
      .and("contain", "Bearer ***")
      .and("not.contain", H.HTTP_ACTIONS_SLACK_BOT_TOKEN);
    cy.findByRole("region", { name: "Raw response" })
      .findByText("200")
      .scrollIntoView()
      .should("be.visible");
    cy.findByRole("region", { name: "Raw response" }).should(
      "not.contain",
      H.HTTP_ACTIONS_SLACK_BOT_TOKEN,
    );
    H.getHttpActionsTestBackendRequests().then((requests) => {
      const calls = requests.filter(
        ({ path }) => path === "/echo/chat.postMessage",
      );
      expect(calls).to.have.length(1);
      const [call] = calls;
      expect(call.method).to.eq("POST");
      expect(call.headers.authorization).to.eq(
        `Bearer ${H.HTTP_ACTIONS_SLACK_BOT_TOKEN}`,
      );
      expect(JSON.parse(call.body)).to.deep.eq({
        channel: H.HTTP_ACTIONS_SLACK_CHANNEL,
        text: "Deploy finished",
      });
    });

    cy.log("save it, and read it back");
    cy.findByTestId("http-action-header")
      .findByRole("button", { name: "Save" })
      .click();
    cy.wait("@createAction")
      .its("response.body.id")
      .then((actionId: number) => {
        cy.location("pathname").should(
          "eq",
          `/data-studio/http-actions/${actionId}/test`,
        );
        cy.request<HttpProviderAction>(`/api/action/${actionId}`)
          .its("body.http_action_provider")
          .should("deep.include", {
            template: "slack/post_message",
            config: { channel: H.HTTP_ACTIONS_SLACK_CHANNEL },
            env: { slack_api_url: "slack_echo_url" },
            parameters: { text: { max_length: 100 } },
          });

        cy.log("reopening it shows what was saved");
        H.DataStudio.breadcrumbs()
          .findByRole("link", { name: "HTTP actions" })
          .click();
        cy.findByRole("row", { name: new RegExp(SLACK_ACTION_NAME) }).click();
        cy.findByRole("tab", { name: "Definition" }).click();
        cy.findByRole("region", { name: "Text" }).within(() => {
          cy.findByRole("textbox", { name: "Maximum length" }).should(
            "have.value",
            "100",
          );
          cy.findByText("Template: 40000")
            .scrollIntoView()
            .should("be.visible");
        });
        cy.findByRole("region", { name: "Variable bindings" })
          .should("contain", "slack_echo_url")
          .and("contain", "127.0.0.1:4600/echo");

        cy.log("detach it, keeping the request it resolves to");
        cy.findByRole("button", { name: "Detach to HTTP request" })
          .should("be.enabled")
          .click();
        H.modal().findByRole("button", { name: "Detach" }).click();
        cy.wait("@updateAction");
        // The save's toast can still be up.
        H.undoToastListContainer().should(
          "contain.text",
          `${SLACK_ACTION_NAME} detached from its template`,
        );
        cy.findByTestId("http-request-editor").within(() => {
          cy.findByLabelText("URL")
            .should("be.enabled")
            .and("have.value", SLACK_RESOLVED_URL);
          cy.findByDisplayValue("Authorization").should("be.visible");
          cy.findByDisplayValue("Bearer {{secrets.slack_bot_token}}").should(
            "have.attr",
            "aria-label",
            "Header value",
          );
        });
        cy.request<HttpRequestAction>(`/api/action/${actionId}`)
          .its("body")
          .then(({ type, http_action }) => {
            expect(type).to.eq("http_action");
            const { request, parameters = [], secrets, env } = http_action;
            expect(request).to.deep.eq({
              method: "POST",
              url: SLACK_RESOLVED_URL,
              headers: {
                Authorization: "Bearer {{secrets.slack_bot_token}}",
                "Content-Type": "application/json; charset=utf-8",
              },
              body: {
                type: "json",
                content: {
                  channel: H.HTTP_ACTIONS_SLACK_CHANNEL,
                  text: "{{params.text}}",
                  thread_ts: "{{params.thread_ts}}",
                },
              },
            });
            expect(
              parameters.find(({ slug }) => slug === "text"),
            ).to.deep.include({ type: "string", max_length: 100 });
            expect(secrets).to.deep.eq(["slack_bot_token"]);
            expect(env).to.deep.eq(["slack_echo_url"]);
          });
      });
  });

  it("names the apps that list an action when it's archived, and changes an app's allowed actions", () => {
    syncFixtureRepository("read-write", { withApp: true });
    findHttpActionId(NESTED_ERROR_ENTITY_ID).as("nestedErrorId");
    cy.get<number>("@nestedErrorId").then((actionId) =>
      cy.request("PUT", `/api/action/${actionId}`, { archived: true }),
    );

    cy.log("the action is used by the app, which lists it");
    findHttpActionId(H.REQUEST_DISCOUNT_ENTITY_ID).then((actionId) =>
      cy.visit(`/data-studio/http-actions/${actionId}/used-by`),
    );
    cy.findByTestId("http-action-used-by")
      .findByRole("link", { name: APP_NAME })
      .click();
    cy.findByRole("tab", { name: "Actions" }).click();
    cy.findByTestId("data-app-actions")
      .findByRole("row", { name: /requestDiscount/ })
      .should("contain", "HTTP request")
      .click();

    cy.log("archiving it warns that the app stops opening");
    cy.findByRole("button", { name: "Action options" }).click();
    H.popover()
      .findByRole("menuitem", { name: /Archive/ })
      .click();
    H.modal().within(() => {
      cy.findByText("These apps list it and will stop opening:").should(
        "be.visible",
      );
      cy.findByRole("listitem").should("have.text", APP_NAME);
      cy.findByRole("button", { name: "Archive" }).click();
    });
    cy.wait("@updateAction");
    cy.findByTestId("http-actions-page").within(() => {
      cy.findByRole("row", { name: /echoTypes/ }).should("be.visible");
      cy.findByRole("row", { name: /requestDiscount/ }).should("not.exist");
    });

    cy.log("an action no app lists is deleted from the archive");
    cy.findByRole("button", { name: "HTTP action options" }).click();
    H.popover()
      .findByRole("menuitem", { name: /View archived HTTP actions/ })
      .click();
    cy.findByTestId("archived-http-actions-page").within(() => {
      cy.findByRole("row", { name: /requestDiscount/ }).should(
        "contain",
        "1 app",
      );
      cy.findByRole("button", { name: "nestedError options" }).click();
    });
    H.popover()
      .findByRole("menuitem", { name: /Delete permanently/ })
      .click();
    H.modal().within(() => {
      cy.findByText("This can't be undone.").should("be.visible");
      cy.findByRole("button", { name: "Delete permanently" }).click();
    });
    cy.wait("@deleteAction");
    cy.findByTestId("archived-http-actions-page").within(() => {
      cy.findByRole("row", { name: /requestDiscount/ }).should("be.visible");
      cy.findByRole("row", { name: /nestedError/ }).should("not.exist");
    });
    cy.get<number>("@nestedErrorId").then((actionId) =>
      cy
        .request({ url: `/api/action/${actionId}`, failOnStatusCode: false })
        .its("status")
        .should("eq", 404),
    );

    cy.log("the app shows the archived action as missing");
    cy.findByTestId("archived-http-actions-page")
      .findByRole("row", { name: /requestDiscount/ })
      .click();
    cy.findByRole("alert", { name: "This HTTP action is archived" }).should(
      "be.visible",
    );
    cy.findByRole("tab", { name: "Used by" }).click();
    cy.findByTestId("http-action-used-by")
      .findByRole("link", { name: APP_NAME })
      .click();
    cy.findByRole("tab", { name: "Actions" }).click();
    cy.findByTestId("data-app-actions")
      .findByRole("row", { name: /Missing action/ })
      .should("contain", H.REQUEST_DISCOUNT_ENTITY_ID);
    cy.request<DataApp>(`/api/ee/apps/${APP_SLUG}`)
      .its("body.missing_actions")
      .should("deep.eq", [H.REQUEST_DISCOUNT_ENTITY_ID]);

    cy.log("restoring it brings it back to the app");
    H.DataStudio.nav().findByRole("link", { name: "HTTP actions" }).click();
    cy.findByRole("button", { name: "HTTP action options" }).click();
    H.popover()
      .findByRole("menuitem", { name: /View archived HTTP actions/ })
      .click();
    cy.findByTestId("archived-http-actions-page")
      .findByRole("button", { name: "requestDiscount options" })
      .click();
    H.popover()
      .findByRole("menuitem", { name: /Restore/ })
      .click();
    H.modal().within(() => {
      cy.findByText("These apps list it and can use it again:").should(
        "be.visible",
      );
      cy.findByRole("listitem").should("have.text", APP_NAME);
      cy.findByRole("button", { name: "Restore" }).click();
    });
    cy.wait("@updateAction");
    cy.findByTestId("archived-http-actions-page").should(
      "contain",
      "No archived HTTP actions",
    );

    cy.log("allow another action in the app, then remove it");
    H.DataStudio.nav().findByRole("link", { name: "Data apps" }).click();
    cy.findByTestId("data-app-list")
      .findByRole("row", { name: new RegExp(APP_NAME) })
      .click();
    cy.findByRole("tab", { name: "Actions" }).click();
    cy.findByTestId("data-app-actions").within(() => {
      cy.findByRole("row", { name: /requestDiscount/ }).should(
        "contain",
        "HTTP request",
      );
      cy.findByRole("button", { name: /Allow HTTP action/ })
        .should("be.enabled")
        .click();
    });
    H.modal().findByLabelText("HTTP action").click();
    pickOption("echoTypes");
    H.modal().findByRole("button", { name: "Allow" }).click();
    cy.wait("@setAllowedActions");
    cy.findByTestId("data-app-actions")
      .findByRole("row", { name: /echoTypes/ })
      .should("be.visible");
    cy.request<DataApp>(`/api/ee/apps/${APP_SLUG}`)
      .its("body.allowed_actions")
      .should("have.members", [
        H.REQUEST_DISCOUNT_ENTITY_ID,
        ECHO_TYPES_ENTITY_ID,
      ]);

    cy.findByTestId("data-app-actions")
      .findByRole("button", { name: "echoTypes options" })
      .click();
    H.popover()
      .findByRole("menuitem", { name: /Remove from allowed actions/ })
      .should("be.enabled")
      .click();
    cy.wait("@setAllowedActions");
    cy.findByTestId("data-app-actions").within(() => {
      cy.findByRole("row", { name: /requestDiscount/ }).should("be.visible");
      cy.findByRole("row", { name: /echoTypes/ }).should("not.exist");
    });
    cy.request<DataApp>(`/api/ee/apps/${APP_SLUG}`)
      .its("body.allowed_actions")
      .should("deep.eq", [H.REQUEST_DISCOUNT_ENTITY_ID]);
  });

  it("keeps an action from a read-only repository managed in git", () => {
    syncFixtureRepository("read-only", { withApp: false });

    findHttpActionId(H.REQUEST_DISCOUNT_ENTITY_ID).then((actionId) => {
      cy.log("the server refuses to change it");
      cy.request({
        method: "PUT",
        url: `/api/action/${actionId}`,
        body: { archived: true },
        failOnStatusCode: false,
      })
        .its("status")
        .should("eq", 403);

      cy.visit(`/data-studio/http-actions/${actionId}`);
    });
    cy.findByTestId("http-action-page").within(() => {
      cy.findByRole("alert", { name: "Managed in git" }).should(
        "contain",
        "Remote sync is read-only, so HTTP actions can only be changed in the repository.",
      );
      cy.findByLabelText("URL")
        .should("be.disabled")
        .and(
          "have.value",
          "{{env.crm_base_url}}/api/v2/deals/{{params.deal_id}}/discounts",
        );
      cy.findByLabelText("Method").should("be.disabled");
      cy.findByRole("button", { name: "Action options" }).should("not.exist");
      cy.findByRole("button", { name: "Save" }).should("not.exist");
    });

    H.DataStudio.breadcrumbs()
      .findByRole("link", { name: "HTTP actions" })
      .click();
    cy.findByTestId("http-actions-page").within(() => {
      cy.findByRole("alert", { name: "Managed in git" }).should("be.visible");
      cy.findByRole("row", { name: /requestDiscount/ }).should("be.visible");
      cy.findByRole("button", { name: /New/ }).should("not.exist");
      cy.findByRole("button", { name: "requestDiscount options" }).should(
        "not.exist",
      );
    });
  });
});

/**
 * Imports every HTTP action of the test backend's `actions/`, and with `withApp` the Discounts app, the only app,
 * which lists requestDiscount alone, from a repository the instance syncs with `syncType`.
 */
function syncFixtureRepository(
  syncType: "read-write" | "read-only",
  { withApp }: { withApp: boolean },
) {
  H.setupGitSync();
  if (withApp) {
    H.copyDataAppsFixture(H.HTTP_ACTIONS_DISCOUNTS_REPOSITORY);
  }
  cy.task("copyDirectory", {
    source: H.HTTP_ACTIONS_TEST_BACKEND_ACTIONS,
    destination: `${H.LOCAL_GIT_PATH}/actions`,
  });
  H.commitToRepo("Add the HTTP actions");
  H.configureGitAndPullChanges(syncType);
}

function findHttpActionId(entityId: string): Cypress.Chainable<number> {
  return cy
    .request<HttpAction[]>({ url: "/api/action", qs: { type: "http_action" } })
    .then(({ body: actions }) => {
      const action = actions.find((action) => action.entity_id === entityId);
      if (action === undefined) {
        throw new Error(`No HTTP action has the entity id ${entityId}.`);
      }
      return action.id;
    });
}

/** Picks `name` in the open dropdown of a select. */
function pickOption(name: string) {
  H.popover().findByRole("option", { name }).click();
}

// CodeMirror reads a paste from its event, where typing would trigger its bracket closing and completions.
function pasteIntoCodeEditor(name: string, text: string) {
  cy.findByRole("textbox", { name }).then(($editor) => {
    const clipboardData = new DataTransfer();
    clipboardData.setData("text/plain", text);
    $editor[0].dispatchEvent(
      new ClipboardEvent("paste", {
        bubbles: true,
        cancelable: true,
        clipboardData,
      }),
    );
  });
}
