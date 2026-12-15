const { H } = cy;
import { SAMPLE_DB_ID, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import { ORDERS_QUESTION_ID } from "e2e/support/cypress_sample_instance_data";

// The UI rules of the "View data" and "Create queries" columns are covered by
// ViewDataPermissions.unit.spec.tsx and CreateQueriesPermissions.unit.spec.tsx.
// These tests cover what needs the backend: saving, and enforcing the values.

const {
  ACCOUNTS_ID,
  ANALYTIC_EVENTS_ID,
  FEEDBACK_ID,
  INVOICES_ID,
  ORDERS_ID,
  PEOPLE_ID,
  PRODUCTS_ID,
  REVIEWS_ID,
} = SAMPLE_DATABASE;
const { ALL_USERS_GROUP, COLLECTION_GROUP, DATA_GROUP } = USER_GROUPS;

const SAMPLE_DB_TABLE_IDS = [
  ACCOUNTS_ID,
  ANALYTIC_EVENTS_ID,
  FEEDBACK_ID,
  INVOICES_ID,
  ORDERS_ID,
  PEOPLE_ID,
  PRODUCTS_ID,
  REVIEWS_ID,
];

const SAMPLE_DB_TABLE_NAMES = [
  "Accounts",
  "Analytic Events",
  "Feedback",
  "Invoices",
  "Orders",
  "People",
  "Products",
  "Reviews",
];

const DATA_ACCESS_PERM_IDX = 0;
const CREATE_QUERIES_PERM_IDX = 1;

describe("scenarios > admin > permissions > view data > save", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  it("should save view data from 'can view' to 'blocked' and back from the database view", () => {
    cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");
    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);

    H.modifyPermission("All Users", DATA_ACCESS_PERM_IDX, "Blocked");
    H.savePermissions();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    cy.reload();
    H.assertPermissionForItem("All Users", DATA_ACCESS_PERM_IDX, "Blocked");

    H.modifyPermission("All Users", DATA_ACCESS_PERM_IDX, "Can view");
    H.savePermissions();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    cy.reload();
    H.assertPermissionForItem("All Users", DATA_ACCESS_PERM_IDX, "Can view");
  });

  it("should keep existing row and column security when sandboxing the last table in a schema", () => {
    SAMPLE_DB_TABLE_IDS.filter((tableId) => tableId !== ORDERS_ID).forEach(
      (tableId) => {
        cy.sandboxTable({ group_id: ALL_USERS_GROUP, table_id: tableId });
      },
    );

    cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");
    cy.visit(
      `/admin/permissions/data/group/${ALL_USERS_GROUP}/database/${SAMPLE_DB_ID}/schema/PUBLIC`,
    );

    H.modifyPermission(
      "Orders",
      DATA_ACCESS_PERM_IDX,
      "Row and column security",
    );
    configureOrdersSandbox();

    H.savePermissions();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    cy.request<{ group_id: number; table_id: number }[]>(
      "GET",
      "/api/mt/gtap",
    ).then(({ body: sandboxes }) => {
      const sandboxedTableIds = sandboxes
        .filter((sandbox) => sandbox.group_id === ALL_USERS_GROUP)
        .map((sandbox) => sandbox.table_id)
        .sort((a, b) => a - b);

      expect(sandboxedTableIds).to.deep.equal(
        [...SAMPLE_DB_TABLE_IDS].sort((a, b) => a - b),
      );
    });

    cy.reload();
    H.assertPermissionTable(
      SAMPLE_DB_TABLE_NAMES.map((name) => [
        name,
        "Row and column security",
        "Query builder only",
        "1 million rows",
        "No",
      ]),
    );
  });

  it("should allow you to sandbox view permissions and also edit the create queries permissions and saving should persist both (metabase#46450)", () => {
    cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");
    cy.visit(`/admin/permissions/data/group/${ALL_USERS_GROUP}`);

    cy.get("a").contains("Sample Database").click();

    H.modifyPermission(
      "Orders",
      DATA_ACCESS_PERM_IDX,
      "Row and column security",
    );
    configureOrdersSandbox();

    H.modifyPermission("Orders", CREATE_QUERIES_PERM_IDX, "Query builder only");

    H.savePermissions();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    const assertOrdersPermissions = () => {
      H.assertPermissionForItem(
        "Orders",
        DATA_ACCESS_PERM_IDX,
        "Row and column security",
      );
      H.assertPermissionForItem(
        "Orders",
        CREATE_QUERIES_PERM_IDX,
        "Query builder only",
      );
    };

    assertOrdersPermissions();
    cy.reload();
    assertOrdersPermissions();
  });

  it(
    "should allow you to impersonate view permissions and also edit the create queries permissions and saving should persist both (metabase#46450)",
    { tags: "@external" },
    () => {
      H.restore("postgres-12");
      H.createTestRoles({ type: "postgres" });
      cy.signInAsAdmin();
      H.activateToken("pro-self-hosted");

      cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");
      cy.visit(`/admin/permissions/data/group/${ALL_USERS_GROUP}`);

      // The backend reports impersonation support for Postgres but not for H2
      H.selectPermissionRow("Sample Database", DATA_ACCESS_PERM_IDX);
      H.popover()
        .should("contain", "Blocked")
        .and("not.contain", "Impersonated");
      cy.realPress("Escape");

      H.modifyPermission("QA Postgres12", DATA_ACCESS_PERM_IDX, "Impersonated");

      H.selectImpersonatedAttribute("role");
      H.saveImpersonationSettings();

      H.modifyPermission(
        "QA Postgres12",
        CREATE_QUERIES_PERM_IDX,
        "Query builder only",
      );

      H.savePermissions();
      cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

      const assertPostgresPermissions = () => {
        H.assertPermissionForItem(
          "QA Postgres12",
          DATA_ACCESS_PERM_IDX,
          "Impersonated",
        );
        H.assertPermissionForItem(
          "QA Postgres12",
          CREATE_QUERIES_PERM_IDX,
          "Query builder only",
        );
      };

      assertPostgresPermissions();
      cy.reload();
      assertPostgresPermissions();
    },
  );
});

describe("scenarios > admin > permissions > view data > impersonated", () => {
  beforeEach(() => {
    H.restore("postgres-12");
    H.createTestRoles({ type: "postgres" });
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  it(
    "impersonation modal should be positioned behind the page leave confirmation modal",
    { tags: "@external" },
    () => {
      cy.visit(`/admin/permissions/data/group/${ALL_USERS_GROUP}`);

      H.modifyPermission("QA Postgres12", DATA_ACCESS_PERM_IDX, "Impersonated");

      H.selectImpersonatedAttribute("role");
      H.saveImpersonationSettings();

      H.modifyPermission(
        "QA Postgres12",
        DATA_ACCESS_PERM_IDX,
        "Edit Impersonated",
      );

      cy.findByRole("dialog").findByText("Edit settings").click();

      // .click() fails when another element covers the target, so these
      // clicks check that the confirmation is on top
      cy.log("Page leave confirmation should be on top");
      cy.findByTestId("leave-confirmation")
        .as("leaveConfirmation")
        .findByText("Discard your changes?")
        .should("be.visible");

      cy.log("Cancel page leave");
      cy.get("@leaveConfirmation").findByText("Cancel").click();

      cy.log("Ensure the impersonation modal is still open");
      cy.findByRole("dialog")
        .findByText("Map a user attribute to database roles")
        .should("be.visible");

      cy.log("Go to settings");
      cy.findByRole("dialog").findByText("Edit settings").click();
      cy.get("@leaveConfirmation").findByText("Discard changes").click();

      cy.focused().should("have.attr", "placeholder", "username");
    },
  );
});

describe("scenarios > admin > permissions > create queries > save", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should save 'query builder only' for a database in the group view", () => {
    // Without a token there is no "View data" column
    const OSS_CREATE_QUERIES_PERM_IDX = 0;

    cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");
    cy.visit(`/admin/permissions/data/group/${COLLECTION_GROUP}`);

    H.assertPermissionTable([["Sample Database", "No"]]);

    H.modifyPermission(
      "Sample Database",
      OSS_CREATE_QUERIES_PERM_IDX,
      "Query builder only",
    );

    cy.findByTestId("edit-bar").button("Save changes").click();
    H.modal().within(() => {
      cy.findByText("Save permissions?");
      cy.contains(
        "collection will only be able to use the query builder for Sample Database.",
      );
      cy.button("Yes").click();
    });
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    cy.log(
      "without a reload, the next save uses the revision of the first one (metabase#37811)",
    );
    cy.intercept("GET", `/api/permissions/graph/group/${DATA_GROUP}`).as(
      "dataGroupGraph",
    );
    H.selectSidebarItem("data");
    cy.wait("@dataGroupGraph");
    H.modifyPermission("Sample Database", OSS_CREATE_QUERIES_PERM_IDX, "No");
    cy.button("Refresh the page").should("not.exist");
    H.savePermissions();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);

    cy.log("both saves persist");
    cy.reload();
    H.assertPermissionTable([["Sample Database", "No"]]);

    H.selectSidebarItem("collection");
    H.assertPermissionTable([["Sample Database", "Query builder only"]]);

    cy.findByTextEnsureVisible("Sample Database").click();
    H.assertPermissionTable(
      SAMPLE_DB_TABLE_NAMES.map((name) => [name, "Query builder only"]),
    );
  });
});

// ENFORCEMENT RELATED TESTS

describe("scenarios > admin > permissions > view data > blocked (enforcement)", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  it("should deny view access to a query builder question that makes use of a blocked database", () => {
    assertCollectionGroupUserHasAccess(ORDERS_QUESTION_ID);
    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);
    removeCollectionGroupPermissions();
    assertCollectionGroupHasNoAccess(ORDERS_QUESTION_ID);
  });

  it("should deny view access to query builder questions using a blocked table and to any native question", () => {
    H.createNativeQuestion({
      native: { query: "select 1" },
    }).then(({ body: { id: nativeQuestionId } }) => {
      assertCollectionGroupUserHasAccess(ORDERS_QUESTION_ID);
      assertCollectionGroupUserHasAccess(nativeQuestionId);
      cy.visit(
        `/admin/permissions/data/database/${SAMPLE_DB_ID}/schema/PUBLIC/table/${ORDERS_ID}`,
      );
      removeCollectionGroupPermissions();
      assertCollectionGroupHasNoAccess(ORDERS_QUESTION_ID);
      assertCollectionGroupHasNoAccess(nativeQuestionId);
    });
  });
});

function configureOrdersSandbox() {
  H.modal().within(() => {
    cy.findByText("Configure row and column security for this table");
    cy.button("Save").should("be.disabled");
    cy.findByText("Pick a column").click();
  });
  H.popover().findByText("User ID").click();
  H.modal().findByPlaceholderText("Pick a user attribute").click();
  H.popover().findByText("attr_uid").click();
  H.modal().button("Save").click();
}

function lackPermissionsView(shouldExist: boolean) {
  cy.findByText("Sorry, you don't have permission to run this query.").should(
    shouldExist ? "exist" : "not.exist",
  );
}

// NOTE: all helpers below make user of the "sandboxed" user and "collection" group to test permissions
// as this user is of only one group and has permission to view existing question

function assertCollectionGroupUserHasAccess(questionId: number) {
  cy.signOut();
  cy.signIn("sandboxed");

  H.visitQuestion(questionId);
  cy.findByTestId("query-visualization-root").should("be.visible");
  lackPermissionsView(false);

  cy.signOut();
  cy.signInAsAdmin();
}

function assertCollectionGroupHasNoAccess(questionId: number) {
  cy.signOut();
  cy.signIn("sandboxed");

  H.visitQuestion(questionId);

  lackPermissionsView(true);
}

function removeCollectionGroupPermissions() {
  H.assertPermissionForItem("All Users", DATA_ACCESS_PERM_IDX, "Can view");
  H.assertPermissionForItem("collection", DATA_ACCESS_PERM_IDX, "Can view");
  H.modifyPermission("All Users", DATA_ACCESS_PERM_IDX, "Blocked");
  H.modifyPermission("collection", DATA_ACCESS_PERM_IDX, "Blocked");
  H.assertSameBeforeAndAfterSave(() => {
    H.assertPermissionForItem("All Users", DATA_ACCESS_PERM_IDX, "Blocked");
    H.assertPermissionForItem("collection", DATA_ACCESS_PERM_IDX, "Blocked");
  });
}
