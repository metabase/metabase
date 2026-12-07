const { H } = cy;
import { SAMPLE_DB_ID, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import { ORDERS_QUESTION_ID } from "e2e/support/cypress_sample_instance_data";
import {
  DataPermissionValue,
  type DownloadAccessPermission,
  type DownloadPermission,
  type GroupId,
  type GroupsPermissions,
} from "metabase-types/api";

const { ALL_USERS_GROUP, COLLECTION_GROUP, DATA_GROUP } = USER_GROUPS;

const {
  PRODUCTS_ID,
  ORDERS_ID,
  PEOPLE_ID,
  REVIEWS_ID,
  ACCOUNTS_ID,
  ANALYTIC_EVENTS_ID,
  FEEDBACK_ID,
  INVOICES_ID,
} = SAMPLE_DATABASE;

const DATA_ACCESS_PERMISSION_INDEX = 0;
const DOWNLOAD_PERMISSION_INDEX = 2;

describe("scenarios > admin > permissions > data > downloads", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    // Restrict downloads for Collection and Data groups before each test so that they don't override All Users
    setDownloadPermissions({
      [COLLECTION_GROUP]: { schemas: DataPermissionValue.NONE },
      [DATA_GROUP]: { schemas: DataPermissionValue.NONE },
    });
  });

  it("setting downloads permission UI flow should work", () => {
    cy.intercept("PUT", "/api/permissions/graph").as("saveGraph");

    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);

    H.modifyPermission("All Users", DOWNLOAD_PERMISSION_INDEX, "No");

    cy.button("Save changes").click();

    H.modal().button("Yes").click();
    cy.wait("@saveGraph").its("response.statusCode").should("eq", 200);
    cy.reload();

    H.assertPermissionForItem("All Users", DOWNLOAD_PERMISSION_INDEX, "No");
  });

  it("respects 'no download' permissions when 'All users' group data permissions are set to `Blocked` (metabase#22408)", () => {
    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);
    H.modifyPermission("All Users", DATA_ACCESS_PERMISSION_INDEX, "Blocked");

    cy.button("Save changes").click();

    H.modal().within(() => {
      cy.findByText("Save permissions?");
      cy.findByText("Are you sure you want to do this?");
      cy.button("Yes").click();
    });

    // When data permissions are set to `Blocked`, download permissions are automatically revoked
    H.assertPermissionForItem("All Users", DOWNLOAD_PERMISSION_INDEX, "No");

    // Normal user belongs to both "data" and "collection" groups.
    // They both have restricted downloads so this user shouldn't have the right to download anything.
    cy.signInAsNormalUser();

    H.visitQuestion(ORDERS_QUESTION_ID);

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Showing first 2,000 rows");
    cy.findByLabelText("Download results").should("not.exist");
    cy.icon("download").should("not.exist");
  });

  it("limits users from downloading all results", () => {
    // Restrict downloads for All Users
    setDownloadPermissions({
      [ALL_USERS_GROUP]: { schemas: DataPermissionValue.LIMITED },
    });

    cy.signInAsNormalUser();
    H.visitQuestion(ORDERS_QUESTION_ID);
    assertDownloadPerms(
      `@cardQuery${ORDERS_QUESTION_ID}`,
      DataPermissionValue.LIMITED,
    );

    H.downloadAndAssert({
      fileType: "xlsx",
      questionId: ORDERS_QUESTION_ID,
      isDashboard: false,
    });
  });

  describe("native questions", () => {
    beforeEach(() => {
      cy.intercept("POST", "/api/dataset").as("dataset");

      H.createNativeQuestion(
        {
          name: "Native Orders",
          native: {
            query: "select * from orders",
          },
        },
        { wrapId: true, idAlias: "nativeQuestionId" },
      );
    });

    it("lets user download results from native queries", () => {
      cy.signInAsNormalUser();

      cy.get<number>("@nativeQuestionId").then((id) => {
        H.visitQuestion(id);
        assertDownloadPerms(`@cardQuery${id}`, DataPermissionValue.FULL);

        H.downloadAndAssert({
          fileType: "xlsx",
          questionId: id,
          isDashboard: false,
        });

        // Make sure we can download results from an ad-hoc nested query based on a native question
        cy.findByText("Explore results").click();
        cy.wait("@dataset");
        assertDownloadPerms("@dataset", DataPermissionValue.FULL);

        H.downloadAndAssert({ fileType: "xlsx", isDashboard: false });

        // Make sure we can download results from a native model
        cy.request("PUT", `/api/card/${id}`, {
          name: "Native Model",
          type: "model",
        });

        H.visitModel(id);
        assertDownloadPerms(`@modelQuery${id}`, DataPermissionValue.FULL);

        H.downloadAndAssert({
          fileType: "xlsx",
          questionId: id,
          isDashboard: false,
        });
      });
    });

    it("prevents user from downloading a native question even if only one table doesn't have download permissions", () => {
      setDownloadPermissionsForProductsTable(DataPermissionValue.NONE);

      cy.signInAsNormalUser();

      cy.get<number>("@nativeQuestionId").then((id) => {
        H.visitQuestion(id);

        cy.findByText("Showing first 2,000 rows");
        cy.findByLabelText("Download results").should("not.exist");
        cy.icon("download").should("not.exist");

        // Ad-hoc nested query also shouldn't be downloadable
        cy.findByText("Explore results").click();
        cy.wait("@dataset");

        cy.findByText("Showing first 2,000 rows");
        cy.findByLabelText("Download results").should("not.exist");
        cy.icon("download").should("not.exist");

        // Convert question to a model, which also shouldn't be downloadable
        cy.request("PUT", `/api/card/${id}`, {
          name: "Native Model",
          type: "model",
        });

        H.visitModel(id);

        cy.findByText("Showing first 2,000 rows");
        cy.findByLabelText("Download results").should("not.exist");
        cy.icon("download").should("not.exist");
      });
    });

    it("limits download results for a native question even if only one table has `limited` download permissions", () => {
      setDownloadPermissionsForProductsTable(DataPermissionValue.LIMITED);

      cy.signInAsNormalUser();

      cy.get<number>("@nativeQuestionId").then((id) => {
        H.visitQuestion(id);
        assertDownloadPerms(`@cardQuery${id}`, DataPermissionValue.LIMITED);

        H.downloadAndAssert({
          fileType: "xlsx",
          questionId: id,
          isDashboard: false,
        });

        // Ad-hoc nested query based on a native question should also have a download row limit
        cy.findByText("Explore results").click();
        cy.wait("@dataset");
        assertDownloadPerms("@dataset", DataPermissionValue.LIMITED);

        H.downloadAndAssert({ fileType: "xlsx", isDashboard: false });

        // Convert question to a model, which should also have a download row limit
        cy.request("PUT", `/api/card/${id}`, {
          name: "Native Model",
          type: "model",
        });

        H.visitModel(id);
        assertDownloadPerms(`@modelQuery${id}`, DataPermissionValue.LIMITED);

        H.downloadAndAssert({
          fileType: "xlsx",
          questionId: id,
          isDashboard: false,
        });
      });
    });
  });
});

function setDownloadPermissionsForProductsTable(
  permission: DownloadPermission,
) {
  setDownloadPermissions({
    [ALL_USERS_GROUP]: {
      schemas: {
        PUBLIC: {
          [PRODUCTS_ID]: permission,
          [ORDERS_ID]: DataPermissionValue.FULL,
          [PEOPLE_ID]: DataPermissionValue.FULL,
          [REVIEWS_ID]: DataPermissionValue.FULL,
          [ACCOUNTS_ID]: DataPermissionValue.FULL,
          [ANALYTIC_EVENTS_ID]: DataPermissionValue.FULL,
          [FEEDBACK_ID]: DataPermissionValue.FULL,
          [INVOICES_ID]: DataPermissionValue.FULL,
        },
      },
    },
  });
}

function setDownloadPermissions(
  downloadByGroupId: Record<GroupId, DownloadAccessPermission>,
) {
  const groups = Object.fromEntries(
    Object.entries(downloadByGroupId).map(([groupId, download]) => [
      groupId,
      { [SAMPLE_DB_ID]: { download } },
    ]),
  );
  // The graph PUT changes only the permissions it gets, so a group entry
  // with only `download` leaves the group's other permissions as they are.
  // `GroupsPermissions` requires `view-data` in every entry, hence the cast.
  cy.updatePermissionsGraph(groups as unknown as GroupsPermissions);
}

function assertDownloadPerms(
  requestAlias: string,
  downloadPerms: DownloadPermission,
) {
  cy.get(requestAlias)
    .its("response.body.data.download_perms")
    .should("eq", downloadPerms);
}
