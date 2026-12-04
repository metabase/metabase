import { USERS } from "e2e/support/cypress_data";
import {
  JWT_SHARED_SECRET,
  enableJwtAuth,
} from "e2e/support/helpers/e2e-jwt-helpers";

const { H } = cy;

const APP_SLUG = "discounts";
const APP_NAME = "Discounts";
const DISCOUNTS_REPOSITORY = `${Cypress.config("projectRoot")}/e2e/support/assets/data-apps-http-actions`;
const TEST_BACKEND_ACTIONS = `${Cypress.config("projectRoot")}/e2e/support/http-actions-test-backend/actions`;

const REQUEST_DISCOUNT_ENTITY_ID = "2cfpNUk0Pb5sItOz4jVAg";
const REQUEST_DISCOUNT_FILE = "actions/request_discount.yaml";
// The deal the app asks a discount for.
const DEAL_ID = 42;

// The test backend listens on 127.0.0.1 only, where `localhost` may resolve to ::1.
const TEST_BACKEND_URL = "http://127.0.0.1:4600";
const CRM_API_TOKEN = "crm-test-token";

// The iframe loads the SDK and the app's bundle before the app renders.
const APP_LOAD_TIMEOUT = 30000;

const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/** A request in the test backend's log, as much of it as the spec reads. */
type LoggedRequest = {
  method: string;
  path: string;
  status: number;
  headers: Record<string, string | string[] | undefined>;
  identity: {
    status: "absent" | "valid" | "invalid";
    claims?: Record<string, unknown>;
  };
};

describe("scenarios > data apps > HTTP actions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("bleeding-edge");
    cy.task("startHttpActionsTestBackend", {
      jwtSharedSecret: JWT_SHARED_SECRET,
    });

    cy.log("point the actions at the test backend, and let it get identity");
    enableJwtAuth();
    H.updateSetting("http-request-identity-allowed-origins", [
      TEST_BACKEND_URL,
    ]);
    cy.request("POST", "/api/http-request/secret", {
      name: "crm_api_token",
      value: CRM_API_TOKEN,
      allowed_hosts: [TEST_BACKEND_URL],
    });
    cy.request("POST", "/api/http-request/env", {
      name: "crm_base_url",
      value: TEST_BACKEND_URL,
    });

    cy.log("import the app, which lists requestDiscount, and the actions");
    H.setupGitSync();
    H.copyDataAppsFixture(DISCOUNTS_REPOSITORY);
    cy.task("copyDirectory", {
      source: TEST_BACKEND_ACTIONS,
      destination: `${H.LOCAL_GIT_PATH}/actions`,
    });
    H.commitToRepo("Add the discounts app and its HTTP actions");
    H.configureGitAndPullChanges("read-only");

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
    cy.task("stopHttpActionsTestBackend");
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
    cy.request<LoggedRequest[]>(`${TEST_BACKEND_URL}/__requests`).then(
      ({ body: log }) => {
        const calls = log.filter(
          ({ method, path }) =>
            method === "POST" && path === `/api/v2/deals/${DEAL_ID}/discounts`,
        );
        expect(calls.map(({ status }) => status)).to.deep.eq([
          201, 201, 422, 422,
        ]);

        const keys = calls.map(({ headers }) => headers["x-idempotency-key"]);
        keys.forEach((key) => expect(key).to.match(UUID_PATTERN));
        expect(new Set(keys).size, "keys of the three submissions").to.eq(3);
        expect(keys[3], "the retry's key").to.eq(keys[2]);

        calls.forEach(({ identity }, index) => {
          expect(identity.status).to.eq("valid");
          expect(identity.claims).to.include({
            "metabase/token_use": "http-action-identity",
            app: APP_SLUG,
            action: REQUEST_DISCOUNT_ENTITY_ID,
            htm: "POST",
            htu: `${TEST_BACKEND_URL}/api/v2/deals/${DEAL_ID}/discounts`,
            jti: keys[index],
          });
        });

        const [adminCall, financeCall] = calls;
        expect(adminCall.identity.claims).to.include({
          email: USERS.admin.email,
        });
        expect(adminCall.identity.claims?.groups).not.to.include("Finance");
        expect(financeCall.identity.claims).to.include({
          email: USERS.normal.email,
        });
        expect(financeCall.identity.claims?.groups).to.include("Finance");
      },
    );
  });

  it("refuses to open the app once its action is removed from the repository", () => {
    cy.log("the branch drops requestDiscount, and the instance pulls it");
    cy.exec(`git -C ${H.LOCAL_GIT_PATH} rm -q ${REQUEST_DISCOUNT_FILE}`);
    H.commitToRepo("Remove requestDiscount");
    H.configureGitAndPullChanges("read-only");

    cy.log("an admin sees which action is missing");
    H.openDataApp(APP_SLUG);
    H.main()
      .should("contain", "This data app can’t be opened")
      .and("contain", REQUEST_DISCOUNT_ENTITY_ID);

    cy.log("a viewer is told to ask an admin");
    cy.signInAsNormalUser();
    H.openDataApp(APP_SLUG);
    H.main()
      .should("contain", "This data app can’t be opened")
      .and(
        "contain",
        "This app uses an action that no longer exists. Ask an admin to fix it.",
      )
      .and("not.contain", REQUEST_DISCOUNT_ENTITY_ID);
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
