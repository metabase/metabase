const { H } = cy;
import { USER_GROUPS } from "e2e/support/cypress_data";
import { FIRST_COLLECTION_ID } from "e2e/support/cypress_sample_instance_data";

const { ALL_USERS_GROUP, DATA_GROUP } = USER_GROUPS;

const COLLECTION_ACCESS_PERMISSION_INDEX = 0;
const NATIVE_QUERIES_PERMISSION_INDEX = 0;
const EE_DATA_ACCESS_PERMISSION_INDEX = 0;
const OSS_NATIVE_QUERIES_PERMISSION_INDEX = 0;

// The UI of the permissions editor (save bar, leave guards, modals, help,
// collection tree) is covered in Jest, in
// frontend/src/metabase/admin/permissions. These tests write the graph through
// the real backend.
describe("scenarios > admin > permissions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  context("partial updates", () => {
    it(
      "partial data permission updates should not remove permissions from other unmodified groups",
      { tags: "@OSS" },
      () => {
        // check the we have an expected initial state
        cy.visit(`admin/permissions/data/group/${DATA_GROUP}`);
        H.assertPermissionTable([
          ["Sample Database", "Query builder and native"],
        ]);

        // make a change to the permissions of another group
        H.selectSidebarItem("nosql");
        H.assertPermissionTable([["Sample Database", "Query builder only"]]);
        H.modifyPermission(
          "Sample Database",
          NATIVE_QUERIES_PERMISSION_INDEX,
          "No",
        );

        // observe the save change request and assert that we don't get back
        // values for groups we did not modify
        cy.intercept("PUT", "/api/permissions/graph").as("updateGraph");

        // save changes
        cy.button("Save changes").click();
        H.modal().within(() => {
          cy.button("Yes").click();
        });

        cy.wait("@updateGraph").then((interception) => {
          const requestGroupIds = Object.keys(interception.request.body.groups);
          const responseGroupIds = Object.keys(
            interception.response?.body.groups,
          );
          expect(requestGroupIds).to.deep.equal(responseGroupIds);
        });

        // make sure that our other group's permission data did not get changed
        H.selectSidebarItem("data");
        H.assertPermissionTable([
          ["Sample Database", "Query builder and native"],
        ]);
      },
    );

    it("partial collection permission updates should not prevent user from making further changes, and persist", () => {
      cy.visit("/admin/permissions/collections");

      H.selectSidebarItem("First collection");

      H.modifyPermission(
        "All Users",
        COLLECTION_ACCESS_PERMISSION_INDEX,
        "View",
        // @ts-expect-error the JS helper infers `null` for its default
        false,
      );

      cy.intercept("PUT", "/api/collection/graph?skip-graph=true").as(
        "updateGraph",
      );

      cy.button("Save changes").click();
      H.modal().within(() => {
        cy.button("Yes").click();
      });

      cy.wait("@updateGraph").then((interception) => {
        cy.log("should skip graph in request and response");
        expect(interception.response?.body).to.not.haveOwnProperty("groups");
      });

      H.selectSidebarItem("First collection");

      H.modifyPermission(
        "nosql",
        COLLECTION_ACCESS_PERMISSION_INDEX,
        "Curate",
        // @ts-expect-error the JS helper infers `null` for its default
        false,
      );

      cy.button("Save changes").click();
      H.modal().within(() => {
        cy.button("Yes").click();
      });

      cy.wait("@updateGraph").then((interception) => {
        cy.log("should not send previously saved edits");
        expect(interception.request.body.groups).to.not.haveOwnProperty(
          String(ALL_USERS_GROUP),
        );

        cy.log("should not fail when making multiple rounds of edits");
        expect(interception.response?.statusCode).to.equal(200);
      });

      cy.log("both rounds of edits persist");
      cy.visit(`/admin/permissions/collections/${FIRST_COLLECTION_ID}`);
      H.assertPermissionForItem(
        "All Users",
        COLLECTION_ACCESS_PERMISSION_INDEX,
        "View",
      );
      H.assertPermissionForItem(
        "nosql",
        COLLECTION_ACCESS_PERMISSION_INDEX,
        "Curate",
      );
    });
  });
});

describe("scenarios > admin > permissions > downgrade ee to oss", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  // we have a case where users may be downgraded for not paying but then will sort out billing and upgrade back to EE again.
  // we want to make sure that the users can still modify create-queries permissions with view-data values that would
  // normally disable the input (e.g. blocked, legacy-no-self-service) in EE. when modifying a row like that, we want the
  // view-data permissions to go up to unrestricted.

  it("should allow users to edit permissions after downgrading EE to OSS", () => {
    cy.visit(`/admin/permissions/data/group/${ALL_USERS_GROUP}`);
    H.modifyPermission(
      "Sample Database",
      EE_DATA_ACCESS_PERMISSION_INDEX,
      "Blocked",
    );
    cy.button("Save changes").click();
    H.modal().within(() => {
      cy.findByText("Save permissions?");
      cy.button("Yes").click();
    });

    H.deleteToken().then(() => {
      cy.reload();

      H.assertPermissionTable([["Sample Database", "No"]]);

      H.isPermissionDisabled(
        "Sample Database",
        OSS_NATIVE_QUERIES_PERMISSION_INDEX,
        "No",
        false,
      );

      H.modifyPermission(
        "Sample Database",
        OSS_NATIVE_QUERIES_PERMISSION_INDEX,
        "Query builder and native",
      );
      cy.button("Save changes").click();
      H.modal().within(() => {
        cy.findByText("Save permissions?");
        cy.button("Yes").click();
      });

      H.activateToken("pro-self-hosted").then(() => {
        cy.reload();

        H.assertPermissionTable([
          [
            "Sample Database",
            "Can view",
            "Query builder and native",
            "No",
            "No",
            "No",
            "No",
          ],
        ]);
      });
    });
  });

  // same context as other test, but also make sure that other rows with EE values are
  // unmodified if it's possible to keep their EE view-data values behind the scenes.
  // this will allow users to already have their old EE values when they go to upgrade again.
  it("should preserve unedited EE values in graph when OSS", () => {
    // starting as EE, set a EE only value in the graph
    cy.visit(`/admin/permissions/data/group/${ALL_USERS_GROUP}`);
    H.modifyPermission(
      "Sample Database",
      EE_DATA_ACCESS_PERMISSION_INDEX,
      "Granular",
    );

    // set both people and orders tables to sandboxed (an EE only value)
    [
      ["Orders", "User ID"],
      ["People", "ID"],
    ].forEach(([tableName, colName]) => {
      H.modifyPermission(
        tableName,
        EE_DATA_ACCESS_PERMISSION_INDEX,
        "Row and column security",
      );

      cy.findByText("Pick a column").click();
      H.popover().within(() => {
        cy.findByText(colName).click();
      });
      cy.findByPlaceholderText("Pick a user attribute").click();
      H.popover().within(() => {
        cy.findByText("attr_uid").click();
      });
      cy.button("Save").click();
    });

    // save changes
    cy.button("Save changes").click();
    H.modal().within(() => {
      cy.findByText("Save permissions?");
      cy.button("Yes").click();
    });

    // downgrade to OSS
    H.deleteToken();
    cy.reload();

    H.assertPermissionTable([
      ["Accounts", "No"],
      ["Analytic Events", "No"],
      ["Feedback", "No"],
      ["Invoices", "No"],
      ["Orders", "No"],
      ["People", "No"],
      ["Products", "No"],
      ["Reviews", "No"],
    ]);

    H.modifyPermission(
      "Orders",
      OSS_NATIVE_QUERIES_PERMISSION_INDEX,
      "Query builder only",
    );

    cy.button("Save changes").click();
    H.modal().within(() => {
      cy.findByText("Save permissions?");
      cy.button("Yes").click();
    });

    // upgrade back to EE
    H.activateToken("pro-self-hosted");
    cy.reload();

    H.assertPermissionTable([
      ["Accounts", "Can view", "No", "1 million rows", "No"],
      ["Analytic Events", "Can view", "No", "1 million rows", "No"],
      ["Feedback", "Can view", "No", "1 million rows", "No"],
      ["Invoices", "Can view", "No", "1 million rows", "No"],
      [
        "Orders",
        "Row and column security",
        "Query builder only",
        "1 million rows",
        "No",
      ],
      ["People", "Row and column security", "No", "1 million rows", "No"],
      ["Products", "Can view", "No", "1 million rows", "No"],
      ["Reviews", "Can view", "No", "1 million rows", "No"],
    ]);
  });
});
