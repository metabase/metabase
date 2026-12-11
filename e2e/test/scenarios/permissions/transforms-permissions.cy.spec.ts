const { H } = cy;
import { USER_GROUPS, WRITABLE_DB_ID } from "e2e/support/cypress_data";
import { NORMAL_USER_ID } from "e2e/support/cypress_sample_instance_data";
import { DataPermissionValue } from "metabase-types/api/permissions";

const { ALL_USERS_GROUP, COLLECTION_GROUP, DATA_GROUP } = USER_GROUPS;

const TRANSFORMS_PERMISSION_INDEX = 5;

const SOURCE_TABLE = "Animals";
const TARGET_TABLE = "permission_test_table";
const TARGET_SCHEMA = "Schema A";

describe(
  "scenarios > admin > permissions > transforms permissions",
  { tags: ["@external", "@actions"] },
  () => {
    beforeEach(() => {
      H.restore("postgres-writable");
      H.resetTestTable({ type: "postgres", table: "many_schemas" });
      cy.signInAsAdmin();
      H.activateToken("pro-self-hosted");
      H.updateSetting("transforms-enabled", true);
      H.resyncDatabase({ dbId: WRITABLE_DB_ID, tableName: SOURCE_TABLE });

      cy.intercept("POST", "/api/transform").as("createTransform");
    });

    describe("transforms access with permission granted", () => {
      beforeEach(() => {
        grantTransformsPermissionToAllGroups();
        H.setUserAsAnalyst(NORMAL_USER_ID);
      });

      it("allows user to create a transform via UI, run it and see the result", () => {
        cy.signInAsNormalUser();
        cy.visit("/data-studio/transforms");

        H.DataStudio.Transforms.list().should("be.visible");
        cy.button("Create a transform").should("be.visible").click();
        H.popover().findByText("Query builder").click();

        H.miniPicker().within(() => {
          cy.findByText("Writable Postgres12").click();
          cy.findByText(TARGET_SCHEMA).click();
          cy.findByText(SOURCE_TABLE).click();
        });

        cy.findByTestId("transform-query-editor").button("Save").click();
        H.modal().within(() => {
          cy.findByLabelText("Name").clear().type("User Created Transform");
          cy.findByLabelText("Table name").type(TARGET_TABLE);
          cy.button("Save").click();
        });

        cy.wait("@createTransform")
          .its("response.statusCode")
          .should("eq", 200);

        H.DataStudio.Transforms.runTab().click();
        H.runTransformFromUiAndWaitForStatus("succeeded");

        cy.reload();
        cy.findByTestId("run-status")
          .findByText(/successfully/)
          .should("be.visible");
      });
    });

    describe("transforms access denied without permission", () => {
      beforeEach(() => {
        denyTransformsPermissionToAllGroups();
        H.setUserAsAnalyst(NORMAL_USER_ID, false);
      });

      it("denies user access to a transform page, and from creating and running transforms via API", () => {
        cy.signInAsNormalUser();

        H.getTableId({ databaseId: WRITABLE_DB_ID, name: SOURCE_TABLE }).then(
          (tableId) => {
            cy.request({
              method: "POST",
              url: "/api/transform",
              failOnStatusCode: false,
              body: {
                name: "Unauthorized Transform",
                source: {
                  type: "query",
                  query: {
                    database: WRITABLE_DB_ID,
                    type: "query",
                    query: { "source-table": tableId, limit: 5 },
                  },
                },
                target: {
                  type: "table",
                  database: WRITABLE_DB_ID,
                  name: "unauthorized_table",
                  schema: TARGET_SCHEMA,
                },
              },
            }).then((response) => {
              expect(response.status).to.eq(403);
            });
          },
        );

        cy.signInAsAdmin();
        H.createMbqlTransform({
          sourceTable: SOURCE_TABLE,
          targetTable: TARGET_TABLE,
          targetSchema: TARGET_SCHEMA,
          name: "Admin Only Transform",
        }).then(({ body: transform }) => {
          cy.signInAsNormalUser();
          H.visitTransform(transform.id);

          cy.url().should("include", "/unauthorized");
          cy.findByRole("img", { name: /key/ }).should("exist");

          cy.request({
            method: "POST",
            url: `/api/transform/${transform.id}/run`,
            failOnStatusCode: false,
          }).then((response) => {
            expect(response.status).to.eq(403);
          });
        });
      });
    });

    describe("permission changes affect access immediately", () => {
      it("grants access after permission is added, and revokes it after permission is removed", () => {
        denyTransformsPermissionToAllGroups();
        H.setUserAsAnalyst(NORMAL_USER_ID, false);

        cy.signInAsNormalUser();
        cy.visit("/data-studio/transforms");
        cy.url().should("include", "/unauthorized");
        cy.findByRole("img", { name: /key/ }).should("exist");

        cy.log("Grant the transforms permission in the permissions editor");
        cy.signInAsAdmin();
        cy.intercept("PUT", "/api/permissions/graph").as("savePermissions");
        cy.visit(`/admin/permissions/data/database/${WRITABLE_DB_ID}`);
        H.modifyPermission("All Users", TRANSFORMS_PERMISSION_INDEX, "Yes");
        cy.button("Save changes").click();
        H.modal().within(() => {
          cy.button("Yes").click();
        });
        cy.wait("@savePermissions").then((interception) => {
          expect(
            interception.request.body.groups[ALL_USERS_GROUP][WRITABLE_DB_ID]
              .transforms,
          ).to.equal("yes");
          expect(interception.response?.statusCode).to.equal(200);
        });
        cy.reload();
        H.assertPermissionForItem(
          "All Users",
          TRANSFORMS_PERMISSION_INDEX,
          "Yes",
        );
        H.setUserAsAnalyst(NORMAL_USER_ID);

        cy.signInAsNormalUser();
        cy.visit("/data-studio/transforms");
        getTransformsNavLink().should("be.visible");
        H.DataStudio.Transforms.list().should("be.visible");

        cy.signInAsAdmin();
        denyTransformsPermissionToAllGroups();
        H.setUserAsAnalyst(NORMAL_USER_ID, false);

        cy.signInAsNormalUser();
        cy.visit("/data-studio/transforms");
        cy.url().should("include", "/unauthorized");
        H.DataStudio.Transforms.list().should("not.exist");
      });
    });
  },
);

function grantTransformsPermissionToAllGroups() {
  cy.updatePermissionsGraph({
    [ALL_USERS_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.YES,
      },
    },
    [COLLECTION_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.YES,
      },
    },
    [DATA_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.YES,
      },
    },
  });
}

function denyTransformsPermissionToAllGroups() {
  cy.updatePermissionsGraph({
    [ALL_USERS_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.NO,
      },
    },
    [COLLECTION_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.NO,
      },
    },
    [DATA_GROUP]: {
      [WRITABLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        transforms: DataPermissionValue.NO,
      },
    },
  });
}

function getTransformsNavLink() {
  return H.DataStudio.nav().findByRole("link", { name: "Data transformation" });
}
