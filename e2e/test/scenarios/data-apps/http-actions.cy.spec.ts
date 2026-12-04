import type { Interception } from "cypress/types/net-stubbing";

import { USERS } from "e2e/support/cypress_data";
import { enableJwtAuth } from "e2e/support/helpers/e2e-jwt-helpers";
import { parseJson } from "metabase/utils/json-parse";

const { H } = cy;

const APP_SLUG = "discounts";
const APP_NAME = "Discounts";

// The deal the apps read and ask a discount for.
const DEAL_ID = 42;

const DEAL_DESK_SLUG = "deal-desk";
const DEAL_DESK_NAME = "Deal desk";
const DEAL_DESK_REPOSITORY = `${Cypress.config("projectRoot")}/e2e/support/assets/data-apps-http-actions-deal-desk`;
const GET_DEAL_ENTITY_ID = "ZhmIVEVyR2enkh6OGxWIf";
const LIST_DEAL_ACTIVITY_ENTITY_ID = "5qArm5qgPsmgkiR2ut_Ee";
const POST_DEAL_UPDATE_ENTITY_ID = "2lXHVJYT93B2XGiuHJn3X";
const ADD_DEAL_TAGS_ENTITY_ID = "cjKVq_da8civVM5GaJJaT";
// What the Deal desk app sends, and where the echo endpoint gets it.
const DEAL_ACTIVITY_PATH = `/echo/deals/${DEAL_ID}/activity`;
const DEAL_UPDATE = "Deal 42 is ready for review";
const DEAL_TAGS = ["renewal", "enterprise"];
const DEAL_TAGS_PATH = `/echo/deals/${DEAL_ID}/tags`;

// The iframe loads the SDK and the app's bundle, and logs in, before the app
// renders and reads.
const APP_LOAD_TIMEOUT = 30000;

const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

describe("scenarios > data apps > HTTP actions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("bleeding-edge");
    H.launchHttpActionsTestBackend();

    cy.log("point the actions at the test backend, and let it get identity");
    enableJwtAuth();
    H.updateSetting("http-request-identity-allowed-origins", [
      H.HTTP_ACTIONS_TEST_BACKEND_URL,
    ]);
    H.createHttpActionsCrmValues();

    cy.log(
      "import the apps, Discounts listing requestDiscount and Deal desk the rest, and the actions",
    );
    H.syncHttpActionsRepositories({
      repositories: [H.HTTP_ACTIONS_DISCOUNTS_REPOSITORY, DEAL_DESK_REPOSITORY],
      message: "Add the data apps and their HTTP actions",
    });

    cy.log("share the apps with Finance, whose members approve discounts");
    cy.request<{ id: number }>("POST", "/api/permissions/group", {
      name: "Finance",
    }).then(({ body: group }) => {
      H.addUserToGroup(group.id, USERS.normal.email);
      cy.request("POST", `/api/ee/apps/${APP_SLUG}/groups`, {
        group_ids: [group.id],
      });
      cy.request("POST", `/api/ee/apps/${DEAL_DESK_SLUG}/groups`, {
        group_ids: [group.id],
      });
    });

    cy.intercept("POST", "/api/action/*/execute").as("execute");
  });

  afterEach(() => {
    H.shutdownHttpActionsTestBackend();
  });

  it("sends the viewer's identity and one key per submission, and shows the upstream's refusal", () => {
    cy.log("an admin isn't in Finance, so a 20% discount waits for approval");
    openApp(APP_SLUG, APP_NAME);
    requestDiscount(20);
    H.dataAppIframe(APP_NAME)
      .findByLabelText("Discount status")
      .should("have.text", "pending_approval");

    cy.log("a member of Finance gets the same discount approved");
    cy.signInAsNormalUser();
    openApp(APP_SLUG, APP_NAME);
    requestDiscount(20);
    H.dataAppIframe(APP_NAME).within(() => {
      cy.findByLabelText("Discount status").should("have.text", "approved");
      cy.findByLabelText("Approved by").should("have.text", USERS.normal.email);
    });

    cy.log("the CRM refuses 60%, and a retry is the same submission");
    requestDiscount(60);
    H.dataAppIframe(APP_NAME)
      .findByRole("alert")
      .should("have.text", "Discounts over 50% aren't allowed.");
    H.dataAppIframe(APP_NAME)
      .findByRole("button", { name: "Request discount" })
      .click();
    cy.wait("@execute");

    cy.log("the CRM got who asked, and one idempotency key per submission");
    H.getHttpActionsTestBackendRequests({
      method: "POST",
      path: `/api/v2/deals/${DEAL_ID}/discounts`,
    }).then((calls) => {
      expect(calls.map(({ status }) => status)).to.deep.eq([
        201, 201, 422, 422,
      ]);

      const keys = calls.map(({ headers }) => headers["x-idempotency-key"]);
      keys.forEach((key) => expect(key).to.match(UUID_PATTERN));
      expect(new Set(keys).size, "keys of the three submissions").to.eq(3);
      expect(keys[3], "the retry's key").to.eq(keys[2]);

      calls.forEach(({ identity }, index) => {
        expect(identity.status, "the identity the CRM verified").to.eq("valid");
        expect(identity.claims?.jti, "the identity's jti").to.eq(keys[index]);
      });
    });
  });

  it("reads cached actions on render: one upstream call serves later reads, and pages are read one by one", () => {
    cy.log(
      "clear the results an earlier run kept: the server's cache outlives H.restore()",
    );
    cy.request("POST", `/api/action/${GET_DEAL_ENTITY_ID}/cache/invalidate`);
    cy.request(
      "POST",
      `/api/action/${LIST_DEAL_ACTIVITY_ENTITY_ID}/cache/invalidate`,
    );
    cy.intercept("POST", `/api/action/${GET_DEAL_ENTITY_ID}/execute`).as(
      "readDeal",
    );
    cy.intercept(
      "POST",
      `/api/action/${LIST_DEAL_ACTIVITY_ENTITY_ID}/execute`,
    ).as("readActivity");

    cy.log(
      "the first read of the deal reaches the CRM, and the server keeps it",
    );
    openApp(DEAL_DESK_SLUG, DEAL_DESK_NAME);
    shouldShowDealName();
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByLabelText("Deal amount")
      .should("have.text", "42000");
    cy.wait("@readDeal").then((interception) => {
      const { status, age } = getCacheHeaders(interception);
      expect(status).to.eq("metabase-http-action; fwd=miss; stored; ttl=300");
      expect(age).to.eq(0);
    });

    cy.log("the activity shows its first page, then each next one on demand");
    shouldShowActivityPages(["Page 1"]);
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByRole("button", { name: "Load more" })
      .click();
    shouldShowActivityPages(["Page 1", "Page 2"]);
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByRole("button", { name: "Load more" })
      .click();
    shouldShowActivityPages(["Page 1", "Page 2", "Page 3"]);
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByRole("button", { name: "Load more" })
      .should("not.exist");
    cy.get("@readActivity.all").should("have.length", 3);

    cy.log("a member of Finance opening the app gets the kept deal");
    cy.signInAsNormalUser();
    openApp(DEAL_DESK_SLUG, DEAL_DESK_NAME);
    shouldShowDealName();
    cy.wait("@readDeal").then((interception) => {
      const { status, age } = getCacheHeaders(interception);
      expect(status).to.match(/^metabase-http-action; hit; ttl=\d+$/);
      expect(age).to.be.greaterThan(0);
    });
    shouldShowActivityPages(["Page 1"]);

    cy.log(
      "the app read the deal once per open, and the CRM got one read of it and one of each page",
    );
    cy.get("@readDeal.all").should("have.length", 2);
    H.getHttpActionsTestBackendRequests({
      method: "GET",
      path: `/api/v2/deals/${DEAL_ID}`,
    }).then((dealReads) => {
      expect(dealReads.map(({ status }) => status)).to.deep.eq([200]);
    });
    H.getHttpActionsTestBackendRequests({
      method: "GET",
      path: DEAL_ACTIVITY_PATH,
    }).then((pageReads) => {
      expect(pageReads.map(({ query }) => query.page)).to.deep.eq([
        "1",
        "2",
        "3",
      ]);
    });
  });

  it("runs a template action and sends a list parameter", () => {
    cy.log("point Slack's template at the test backend, with a bot token");
    H.createHttpRequestSecret({
      name: "slack_bot_token",
      value: H.HTTP_ACTIONS_SLACK_BOT_TOKEN,
      allowed_hosts: [H.HTTP_ACTIONS_TEST_BACKEND_URL],
    });
    H.createHttpRequestEnv({
      name: "slack_echo_url",
      value: `${H.HTTP_ACTIONS_TEST_BACKEND_URL}/echo`,
    });
    cy.intercept(
      "POST",
      `/api/action/${POST_DEAL_UPDATE_ENTITY_ID}/execute`,
    ).as("postDealUpdate");
    cy.intercept("POST", `/api/action/${ADD_DEAL_TAGS_ENTITY_ID}/execute`).as(
      "addDealTags",
    );

    cy.log("post the deal's update to Slack, then tag the deal");
    openApp(DEAL_DESK_SLUG, DEAL_DESK_NAME);
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByRole("button", { name: "Post to Slack" })
      .click();
    cy.wait("@postDealUpdate");
    H.dataAppIframe(DEAL_DESK_NAME)
      .findByLabelText("Slack post")
      .should("have.text", "Posted");

    H.dataAppIframe(DEAL_DESK_NAME)
      .findByRole("button", { name: "Tag deal" })
      .click();
    cy.wait("@addDealTags");
    H.dataAppIframe(DEAL_DESK_NAME).within(() => {
      cy.findByLabelText("Sent query").should(
        "have.text",
        "?tag=renewal&tag=enterprise",
      );
      cy.findByLabelText("Sent tags").should(
        "have.text",
        JSON.stringify(DEAL_TAGS),
      );
    });

    cy.log(
      "Slack got the bot token and the message, and the tags went as a repeated key and a JSON array",
    );
    H.getHttpActionsTestBackendRequests({
      method: "POST",
      path: "/echo/chat.postMessage",
    }).then((posts) => {
      expect(posts).to.have.length(1);
      const [post] = posts;
      expect(post.headers.authorization).to.eq(
        `Bearer ${H.HTTP_ACTIONS_SLACK_BOT_TOKEN}`,
      );
      expect(parseJson(post.body)).to.deep.eq({
        channel: H.HTTP_ACTIONS_SLACK_CHANNEL,
        text: DEAL_UPDATE,
      });
    });
    H.getHttpActionsTestBackendRequests({
      method: "POST",
      path: DEAL_TAGS_PATH,
    }).then((taggings) => {
      expect(taggings).to.have.length(1);
      const [tagging] = taggings;
      expect(tagging.query).to.deep.eq({ tag: DEAL_TAGS });
      expect(parseJson(tagging.body)).to.deep.eq({ tags: DEAL_TAGS });
    });
  });
});

function openApp(slug: string, name: string) {
  H.openDataApp(slug);
  H.dataAppIframe(name)
    .findByRole("heading", { name, timeout: APP_LOAD_TIMEOUT })
    .should("be.visible");
}

// The app reads the deal once the SDK has logged in, which can be well after
// its heading shows.
function shouldShowDealName() {
  H.dataAppIframe(DEAL_DESK_NAME)
    .findByLabelText("Deal name", { timeout: APP_LOAD_TIMEOUT })
    .should("have.text", `Deal ${DEAL_ID}`);
}

/** The `Cache-Status` and `X-Metabase-Result-Age` the server answered a read with. */
function getCacheHeaders({ response }: Interception) {
  return {
    status: response?.headers["cache-status"],
    age: Number(response?.headers["x-metabase-result-age"]),
  };
}

function shouldShowActivityPages(pages: string[]) {
  H.dataAppIframe(DEAL_DESK_NAME)
    .findByRole("list", { name: "Activity" })
    .findAllByRole("listitem")
    .should(($items) => {
      expect($items.toArray().map(({ textContent }) => textContent)).to.deep.eq(
        pages,
      );
    });
}

function requestDiscount(discount: number) {
  H.dataAppIframe(APP_NAME).within(() => {
    cy.findByLabelText("Discount").clear().type(String(discount));
    cy.findByRole("button", { name: "Request discount" }).click();
  });
  cy.wait("@execute");
}
