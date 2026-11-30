const { H } = cy;
import { USERS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import { ADMINISTRATORS_GROUP_ID } from "e2e/support/cypress_sample_instance_data";
import type {
  CollectionPermissions,
  CollectionPermissionsGraph,
} from "metabase-types/api";

const { ORDERS_ID } = SAMPLE_DATABASE;

const START_PREVIEW_PATH = "/api/ee/permission_debug/preview/session";
const END_PREVIEW_PATH = `${START_PREVIEW_PATH}/*`;
const TOKEN_HEADER = "x-metabase-preview-token";

const NORMAL_USER_NAME = H.getFullName(USERS.normal);

describe("scenarios > admin > permissions > preview access", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.intercept("POST", START_PREVIEW_PATH).as("startPreview");
    cy.intercept("DELETE", END_PREVIEW_PATH).as("endPreview");
  });

  it("previews a user: shows what they can open, refuses what they can't, and saves nothing", () => {
    H.createCollection({ name: "Shared reports" }).then(({ body }) => {
      createCountQuestion({
        name: "Orders visible to everyone",
        collectionId: Number(body.id),
      }).then(({ body: question }) => {
        cy.wrap(question.id).as("questionId");
      });
      H.createDashboardWithQuestions({
        dashboardDetails: {
          name: "Sales overview",
          collection_id: Number(body.id),
        },
        questions: [
          {
            name: "Orders on the dashboard",
            display: "scalar",
            query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
          },
        ],
      }).then(({ dashboard }) => cy.wrap(dashboard.id).as("dashboardId"));
    });
    createAdminsOnlyQuestion("Orders for admins only").then(({ body }) =>
      cy.wrap(body.id).as("blockedQuestionId"),
    );
    cy.intercept("GET", "/api/card/*").as("getCard");

    openPreviewAccessTab();

    cy.log("Nobody is picked yet");
    H.main()
      .findByText("Select a user or group to see what they can open")
      .should("be.visible");

    cy.findByRole("menuitem", { name: NORMAL_USER_NAME }).click();
    cy.wait("@startPreview").its("response.body.token").as("token");
    cy.findByRole("status", { name: "Previewing as" })
      .should("contain", `Previewing as ${NORMAL_USER_NAME}`)
      .and("contain", "Read-only");

    cy.log("The address box follows the person's way through the frame");
    previewFrameBody("collection/all").findByText("Our analytics").click();
    previewFrameBody("collection/all").findByText("Shared reports").click();
    cy.findByLabelText("Address")
      .invoke("val")
      .should("match", /^\/collection\/\d+$/);

    previewFrameBody("collection/all").findByText("Sales overview").click();
    previewFrameBody("collection/all").should("contain", "18,760");
    cy.get("@dashboardId").then((id) =>
      cy.findByLabelText("Address").should("have.value", `/dashboard/${id}`),
    );

    previewFrameBody("collection/all")
      .findByRole("button", { name: /Back to collections$/ })
      .click();
    previewFrameBody("collection/all")
      .findByText("Orders visible to everyone")
      .click();
    previewFrameBody("collection/all").should("contain", "18,760");

    cy.log("The frame's requests carry the preview token and no cookie");
    cy.wait("@getCard")
      .its("request.headers")
      .should("have.property", TOKEN_HEADER);
    cy.get("@getCard")
      .its("request.headers")
      .should("not.have.property", "cookie");

    cy.log("A question the user can't open shows the SDK's refusal");
    cy.get("@blockedQuestionId").then((id) => {
      openInAddressBox(`/question/${id}`);
      previewFrameBody(`question/${id}`)
        .findByTestId("sdk-error-container")
        .should("contain", "not found");
      previewFrameBody(`question/${id}`).should(
        "not.contain",
        "Orders for admins only",
      );
    });

    cy.log("An item that doesn't exist shows Metabase's not found page");
    openInAddressBox("/dashboard/999999");
    previewFrameBody("dashboard/999999")
      .findByText("We're a little lost...")
      .should("be.visible");

    cy.log("A write is refused, and the frame says so");
    cy.get<number>("@questionId").then((id) => {
      cy.get<string>("@token").then((token) => {
        previewFrameWindow()
          .then((frameWindow) =>
            frameWindow.fetch(`/api/bookmark/card/${id}`, {
              method: "POST",
              headers: { [TOKEN_HEADER]: token },
            }),
          )
          .its("status")
          .should("eq", 403);
      });
    });
    previewFrameBody("dashboard/999999")
      .findByText("This preview is read-only, so your change wasn't saved.")
      .should("be.visible");

    leavePreviewAccessTab();
  });
});

function createCountQuestion({
  name,
  collectionId,
}: {
  name: string;
  collectionId: number;
}) {
  return H.createQuestion({
    name,
    display: "scalar",
    collection_id: collectionId,
    query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
  });
}

function createAdminsOnlyQuestion(name: string) {
  return H.createCollection({ name: "Admins only" }).then(
    ({ body: collection }) => {
      revokeCollectionFromEveryoneButAdmins(Number(collection.id));
      return createCountQuestion({
        name,
        collectionId: Number(collection.id),
      });
    },
  );
}

// A new collection starts with the permissions of the root collection, and the
// default snapshot gives the "collection" group write access to the root.
function revokeCollectionFromEveryoneButAdmins(collectionId: number) {
  cy.request<CollectionPermissionsGraph>("GET", "/api/collection/graph").then(
    ({ body: { groups } }) => {
      const revoked: CollectionPermissions = {};
      Object.keys(groups)
        .filter((groupId) => Number(groupId) !== ADMINISTRATORS_GROUP_ID)
        .forEach((groupId) => {
          revoked[groupId] = { [collectionId]: "none" };
        });
      cy.updateCollectionGraph(revoked);
    },
  );
}

function openPreviewAccessTab() {
  cy.visit("/admin/permissions");
  cy.findByRole("tab", { name: "Preview access" }).click();
}

// A preview's id is reused after each snapshot restore, so a preview still
// open at the end of a case could be ended by its request in the next case.
function leavePreviewAccessTab() {
  cy.findByRole("tab", { name: "Data" }).click();
  cy.wait("@endPreview").its("response.statusCode").should("eq", 204);
}

function openInAddressBox(text: string) {
  cy.findByLabelText("Address").clear().type(`${text}{enter}`);
}

function previewFrame() {
  return cy.findByTitle(`What ${NORMAL_USER_NAME} sees`);
}

/** The body of the frame, once it has loaded the document that opened `loadedItem`. */
function previewFrameBody(loadedItem: string) {
  return previewFrame()
    .its("0.contentDocument")
    .should((document: Document) => {
      expect(document.location.pathname).to.contain(
        `/embed/permission-preview-content/${loadedItem}`,
      );
      expect(document.readyState).to.eq("complete");
    })
    .its("body")
    .then((body) => cy.wrap(body));
}

function previewFrameWindow() {
  return previewFrame().its("0.contentWindow");
}
