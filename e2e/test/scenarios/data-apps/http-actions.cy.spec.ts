import { USERS } from "e2e/support/cypress_data";
import { enableJwtAuth } from "e2e/support/helpers/e2e-jwt-helpers";

const { H } = cy;

const APP_SLUG = "deal-desk";
const APP_NAME = "Deal desk";

// The deal the app works on.
const DEAL_ID = 42;

const REQUEST_DISCOUNT_ENTITY_ID = "2cfpNUk0Pb5sItOz4jVAg";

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
