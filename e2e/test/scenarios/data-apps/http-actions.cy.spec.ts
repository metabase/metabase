import { USERS } from "e2e/support/cypress_data";
import { enableJwtAuth } from "e2e/support/helpers/e2e-jwt-helpers";

const { H } = cy;

const APP_SLUG = "deal-desk";
const APP_NAME = "Deal desk";

// The deal the app works on.
const DEAL_ID = 42;

const REQUEST_DISCOUNT_ENTITY_ID = "2cfpNUk0Pb5sItOz4jVAg";
const GET_DEAL_ENTITY_ID = "ZhmIVEVyR2enkh6OGxWIf";
const LIST_DEAL_ACTIVITY_ENTITY_ID = "5qArm5qgPsmgkiR2ut_Ee";
const POST_DEAL_UPDATE_ENTITY_ID = "2lXHVJYT93B2XGiuHJn3X";
const ADD_DEAL_TAGS_ENTITY_ID = "cjKVq_da8civVM5GaJJaT";
// What the app sends, and where the echo endpoint gets it.
const DEAL_ACTIVITY_PATH = `/echo/deals/${DEAL_ID}/activity`;
const DEAL_UPDATE = "Deal 42 is ready for review";
const DEAL_TAGS = ["renewal", "enterprise"];

// The iframe loads the SDK and the app's bundle, and logs in, before the app
// renders.
const APP_LOAD_TIMEOUT = 30000;

const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

describe("scenarios > data apps > HTTP actions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("bleeding-edge");
    H.launchHttpActionsTestBackend();

    cy.log("sign the identity with the JWT SSO secret");
    enableJwtAuth();
    cy.log(
      "import the app, its actions and their service, and point the service at the test backend",
    );
    H.syncHttpActionsRepository({
      message: "Add the Deal desk app and its HTTP actions",
    });
    H.createHttpActionsCrmValues();

    cy.log("share the app with Finance, whose members approve discounts");
    cy.request<{ id: number }>("POST", "/api/permissions/group", {
      name: "Finance",
    }).then(({ body: group }) => {
      H.addUserToGroup(group.id, USERS.normal.email);
      cy.request("POST", `/api/ee/apps/${APP_SLUG}/groups`, {
        group_ids: [group.id],
      });
      cy.log(
        "Finance reads the Data actions root, which holds the app's actions",
      );
      cy.request("PUT", "/api/collection/graph?force=true&skip_graph=true", {
        namespace: "data-actions",
        groups: { [group.id]: { root: "read" } },
      });
    });
  });

  afterEach(() => {
    H.shutdownHttpActionsTestBackend();
  });

  it("sends the viewer's identity and one key per submission, and shows the upstream's refusal", () => {
    cy.intercept(
      "POST",
      `/api/action/${REQUEST_DISCOUNT_ENTITY_ID}/execute`,
    ).as("requestDiscount");

    cy.log("an admin isn't in Finance, so a 20% discount waits for approval");
    openApp();
    requestDiscount(20);
    app()
      .findByLabelText("Discount status")
      .should("have.text", "pending_approval");

    cy.log("a member of Finance gets the same discount approved");
    cy.signInAsNormalUser();
    openApp();
    requestDiscount(20);
    app().within(() => {
      cy.findByLabelText("Discount status").should("have.text", "approved");
      cy.findByLabelText("Approved by").should("have.text", USERS.normal.email);
    });

    cy.log("the CRM refuses 60%, and a retry is the same submission");
    requestDiscount(60);
    app()
      .findByRole("alert")
      .should("have.text", "Discounts over 50% aren't allowed.");
    app().findByRole("button", { name: "Request discount" }).click();
    cy.wait("@requestDiscount");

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

  it("reads cached actions on render: one upstream call per viewer serves later reads, and pages are read one by one", () => {
    cy.log(
      "clear the results an earlier run kept: the server's cache outlives H.restore()",
    );
    [GET_DEAL_ENTITY_ID, LIST_DEAL_ACTIVITY_ENTITY_ID].forEach((entityId) =>
      cy.request("POST", `/api/ee/http-action/${entityId}/cache/invalidate`),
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
    openApp();
    shouldShowDealName();
    app().findByLabelText("Deal amount").should("have.text", "42000");
    cy.wait("@readDeal");

    cy.log("the activity shows its first page, then each next one on demand");
    shouldShowActivityPages(["Page 1"]);
    loadMoreActivity();
    shouldShowActivityPages(["Page 1", "Page 2"]);
    loadMoreActivity();
    shouldShowActivityPages(["Page 1", "Page 2", "Page 3"]);
    app().findByRole("button", { name: "Load more" }).should("not.exist");
    cy.get("@readActivity.all").should("have.length", 3);

    cy.log("opening the app again gets the kept deal and first page");
    openApp();
    shouldShowDealName();
    cy.wait("@readDeal");
    shouldShowActivityPages(["Page 1"]);

    cy.log(
      "a member of Finance gets results of their own: the CRM is told who reads",
    );
    cy.signInAsNormalUser();
    openApp();
    shouldShowDealName();
    cy.wait("@readDeal");
    shouldShowActivityPages(["Page 1"]);

    cy.log(
      "the app read the deal once per open, and the CRM got one read of each per viewer",
    );
    cy.get("@readDeal.all").should("have.length", 3);
    H.getHttpActionsTestBackendRequests({
      method: "GET",
      path: `/api/v2/deals/${DEAL_ID}`,
    }).then((dealReads) => {
      expect(dealReads.map(({ status }) => status)).to.deep.eq([200, 200]);
    });
    H.getHttpActionsTestBackendRequests({
      method: "GET",
      path: DEAL_ACTIVITY_PATH,
    }).then((pageReads) => {
      expect(pageReads.map(({ query }) => query.page)).to.deep.eq([
        "1",
        "2",
        "3",
        "1",
      ]);
    });
  });

  it("runs an action of the built-in Slack service and sends a list parameter", () => {
    cy.log("point the Slack service at the test backend, with a bot token");
    H.createHttpActionsSlackEchoValues();
    cy.intercept(
      "POST",
      `/api/action/${POST_DEAL_UPDATE_ENTITY_ID}/execute`,
    ).as("postDealUpdate");
    cy.intercept("POST", `/api/action/${ADD_DEAL_TAGS_ENTITY_ID}/execute`).as(
      "addDealTags",
    );

    cy.log("post the deal's update to Slack, then tag the deal");
    openApp();
    app().findByRole("button", { name: "Post to Slack" }).click();
    cy.wait("@postDealUpdate");
    app().findByLabelText("Slack post").should("have.text", "Posted");

    app().findByRole("button", { name: "Tag deal" }).click();
    cy.wait("@addDealTags");
    app().within(() => {
      cy.findByLabelText("Sent query").should(
        "have.text",
        "?tag=renewal&tag=enterprise",
      );
      cy.findByLabelText("Sent tags").should(
        "have.text",
        JSON.stringify(DEAL_TAGS),
      );
    });

    cy.log("Slack got the bot token and the message");
    H.getHttpActionsTestBackendRequests({
      method: "POST",
      path: "/echo/chat.postMessage",
    }).then((posts) => {
      expect(posts).to.have.length(1);
      expect(posts[0]).to.deep.nested.include({
        "headers.authorization": `Bearer ${H.HTTP_ACTIONS_SLACK_BOT_TOKEN}`,
        body: { channel: H.HTTP_ACTIONS_SLACK_CHANNEL, text: DEAL_UPDATE },
      });
    });
  });
});

function app() {
  return H.dataAppIframe(APP_NAME);
}

function openApp() {
  H.openDataApp(APP_SLUG);
  app()
    .findByRole("heading", { name: APP_NAME, timeout: APP_LOAD_TIMEOUT })
    .should("be.visible");
}

function requestDiscount(discount: number) {
  app().within(() => {
    cy.findByLabelText("Discount").clear().type(String(discount));
    cy.findByRole("button", { name: "Request discount" }).click();
  });
  cy.wait("@requestDiscount");
}

// The app reads the deal once the SDK has logged in, which can be well after
// its heading shows.
function shouldShowDealName() {
  app()
    .findByLabelText("Deal name", { timeout: APP_LOAD_TIMEOUT })
    .should("have.text", `Deal ${DEAL_ID}`);
}

function shouldShowActivityPages(pages: string[]) {
  app()
    .findByRole("list", { name: "Activity" })
    .findAllByRole("listitem")
    .should(($items) => {
      expect($items.toArray().map(({ textContent }) => textContent)).to.deep.eq(
        pages,
      );
    });
}

function loadMoreActivity() {
  app().findByRole("button", { name: "Load more" }).click();
}
