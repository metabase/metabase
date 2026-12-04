import { USERS } from "e2e/support/cypress_data";
import { enableJwtAuth } from "e2e/support/helpers/e2e-jwt-helpers";

const { H } = cy;

const APP_SLUG = "discounts";
const APP_NAME = "Discounts";

// The deal the app asks a discount for.
const DEAL_ID = 42;

// The iframe loads the SDK and the app's bundle before the app renders.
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

    cy.log("import the app, which lists requestDiscount, and the actions");
    H.syncHttpActionsRepositories({
      message: "Add the discounts app and its HTTP actions",
    });

    cy.log("share the app with Finance, whose members approve discounts");
    cy.request<{ id: number }>("POST", "/api/permissions/group", {
      name: "Finance",
    }).then(({ body: group }) => {
      H.addUserToGroup(group.id, USERS.normal.email);
      cy.request("POST", `/api/ee/apps/${APP_SLUG}/groups`, {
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
    openDiscountsApp();
    requestDiscount(20);
    H.dataAppIframe(APP_NAME)
      .findByLabelText("Discount status")
      .should("have.text", "pending_approval");

    cy.log("a member of Finance gets the same discount approved");
    cy.signInAsNormalUser();
    openDiscountsApp();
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
});

function openDiscountsApp() {
  H.openDataApp(APP_SLUG);
  H.dataAppIframe(APP_NAME)
    .findByRole("heading", { name: APP_NAME, timeout: APP_LOAD_TIMEOUT })
    .should("be.visible");
}

function requestDiscount(discount: number) {
  H.dataAppIframe(APP_NAME).within(() => {
    cy.findByLabelText("Discount").clear().type(String(discount));
    cy.findByRole("button", { name: "Request discount" }).click();
  });
  cy.wait("@execute");
}
