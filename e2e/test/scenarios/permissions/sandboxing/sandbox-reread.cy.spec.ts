import { SAMPLE_DB_ID, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import type {
  CardId,
  Dataset,
  GroupTableAccessPolicy,
  SandboxQuestion,
} from "metabase-types/api";

const { H } = cy;

const { PRODUCTS, PRODUCTS_ID } = SAMPLE_DATABASE;

const { ALL_USERS_GROUP, COLLECTION_GROUP, DATA_GROUP, READONLY_GROUP } =
  USER_GROUPS;

const GIZMO_COUNT = 51;
const WIDGET_COUNT = 54;

const SOURCE_QUESTION_NAME = "Products of one category";

const getCategoryQuery = (category: string) => ({
  "source-table": PRODUCTS_ID,
  filter: ["=", ["field", PRODUCTS.CATEGORY, null], category],
});

const sandboxedUserShouldSeeProducts = (count: number) => {
  cy.signInAsNormalUser();
  cy.request<Dataset>("POST", "/api/dataset", {
    database: SAMPLE_DB_ID,
    type: "query",
    query: { "source-table": PRODUCTS_ID },
  }).then(({ body }) => {
    expect(body.data.rows).to.have.length(count);
  });
  cy.signInAsAdmin();
};

const openSandboxModal = () => {
  cy.visit(
    `/admin/permissions/data/group/${DATA_GROUP}/database/${SAMPLE_DB_ID}/schema/PUBLIC/${PRODUCTS_ID}/segmented`,
  );
};

const snapshotShouldHaveState = (state: SandboxQuestion["state"]) => {
  cy.request<GroupTableAccessPolicy>(
    "GET",
    `/api/mt/gtap?group_id=${DATA_GROUP}&table_id=${PRODUCTS_ID}`,
  ).then(({ body }) => {
    const snapshot = body.questions.find(
      (question) => question.name === SOURCE_QUESTION_NAME,
    );
    expect(snapshot?.state).to.equal(state);
  });
};

const snapshotRow = () =>
  H.modal().findByRole("listitem", { name: SOURCE_QUESTION_NAME });

const rereadConfirmation = () =>
  cy.findByRole("dialog", { name: "Re-read changed questions?" });

const stageReread = () => {
  openSandboxModal();
  snapshotRow().should("contain", "Original has changed");
  snapshotRow().button("Re-read").click();
  rereadConfirmation().within(() => {
    cy.findByRole("list", { name: "Questions to re-read" }).should(
      "contain",
      SOURCE_QUESTION_NAME,
    );
    cy.button("Re-read").click();
  });
  snapshotRow().should("not.contain", "Original has changed");
  H.modal().button("Save").click();
  cy.findByTestId("edit-bar").should("be.visible");
};

describe("admin > permissions > sandboxes > re-read", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.blockUserGroupPermissions(ALL_USERS_GROUP);
    H.blockUserGroupPermissions(COLLECTION_GROUP);
    H.blockUserGroupPermissions(READONLY_GROUP);

    H.createQuestion({
      name: SOURCE_QUESTION_NAME,
      query: getCategoryQuery("Gizmo"),
    }).then(({ body: sourceQuestion }) => {
      cy.wrap(sourceQuestion.id).as("sourceQuestionId");
      H.createQuestion({
        name: "Products for the group",
        query: { "source-table": `card__${sourceQuestion.id}` },
      }).then(({ body: topQuestion }) => {
        cy.sandboxTable({
          table_id: PRODUCTS_ID,
          group_id: DATA_GROUP,
          source_question_id: topQuestion.id,
        });
      });
    });

    sandboxedUserShouldSeeProducts(GIZMO_COUNT);
    cy.get<CardId>("@sourceQuestionId").then((sourceQuestionId) => {
      cy.request("PUT", `/api/card/${sourceQuestionId}`, {
        dataset_query: {
          database: SAMPLE_DB_ID,
          type: "query",
          query: getCategoryQuery("Widget"),
        },
      });
    });
  });

  it("should enforce a re-read snapshot only after the permissions are saved", () => {
    cy.log("An edit to the source question changes nothing for the group");
    sandboxedUserShouldSeeProducts(GIZMO_COUNT);

    stageReread();
    H.savePermissions();
    sandboxedUserShouldSeeProducts(WIDGET_COUNT);

    snapshotShouldHaveState("current");
  });

  it("should leave the sandbox as it was when the staged re-read is discarded", () => {
    stageReread();
    cy.findByTestId("edit-bar").button("Cancel").click();
    cy.findByTestId("edit-bar").should("not.exist");
    sandboxedUserShouldSeeProducts(GIZMO_COUNT);

    snapshotShouldHaveState("changed");
  });
});
