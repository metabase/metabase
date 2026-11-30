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

const NORMAL_USER_NAME = H.getFullName(USERS.normal);

describe("scenarios > admin > permissions > preview access", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.intercept("POST", START_PREVIEW_PATH).as("startPreview");
    cy.intercept("DELETE", END_PREVIEW_PATH).as("endPreview");
  });

  it("previews a user: shows what they can open and refuses what they can't", () => {
    createCountQuestion({
      name: "Orders visible to everyone",
      tableId: ORDERS_ID,
    }).then(({ body: allowedQuestion }) => {
      createAdminsOnlyQuestion("Orders for admins only").then(
        ({ body: blockedQuestion }) => {
          openPreviewAccessTab();

          cy.log("Nobody is picked yet");
          H.main()
            .findByText("Select a user or group to see what they can open")
            .should("be.visible");

          cy.findByRole("menuitem", { name: NORMAL_USER_NAME }).click();
          cy.wait("@startPreview");
          cy.findByRole("status", { name: "Previewing as" })
            .should("contain", `Previewing as ${NORMAL_USER_NAME}`)
            .and("contain", "Read-only");
          H.main()
            .findByText(
              `Paste a question's link to see it as ${NORMAL_USER_NAME}`,
            )
            .should("be.visible");

          cy.log("A question the user can open renders as they see it");
          openInAddressBox(String(allowedQuestion.id));
          previewFrameBody(NORMAL_USER_NAME, allowedQuestion.id)
            .should("contain", "Orders visible to everyone")
            .and("contain", "18,760");

          cy.log("A question the user can't open shows the SDK's refusal");
          openInAddressBox(`/question/${blockedQuestion.id}`);
          previewFrameBody(NORMAL_USER_NAME, blockedQuestion.id)
            .findByTestId("sdk-error-container")
            .should("contain", "not found");
          previewFrameBody(NORMAL_USER_NAME, blockedQuestion.id).should(
            "not.contain",
            "Orders for admins only",
          );

          leavePreviewAccessTab();
        },
      );
    });
  });
});

function createCountQuestion({
  name,
  tableId,
  collectionId = null,
}: {
  name: string;
  tableId: number;
  collectionId?: number | null;
}) {
  return H.createQuestion({
    name,
    display: "scalar",
    collection_id: collectionId,
    query: { "source-table": tableId, aggregation: [["count"]] },
  });
}

function createAdminsOnlyQuestion(name: string) {
  return H.createCollection({ name: "Admins only" }).then(
    ({ body: collection }) => {
      revokeCollectionFromEveryoneButAdmins(Number(collection.id));
      return createCountQuestion({
        name,
        tableId: ORDERS_ID,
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

function previewFrameBody(personName: string, questionId: number) {
  return cy
    .findByTitle(`What ${personName} sees`)
    .its("0.contentDocument")
    .should((document: Document) => {
      expect(document.location.pathname).to.contain(
        `/embed/permission-preview-content/question/${questionId}`,
      );
      expect(document.readyState).to.eq("complete");
    })
    .its("body")
    .then((body) => cy.wrap(body));
}
