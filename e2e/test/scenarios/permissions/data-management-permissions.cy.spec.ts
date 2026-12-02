const { H } = cy;
import { SAMPLE_DB_ID, SAMPLE_DB_SCHEMA_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { ORDERS, ORDERS_ID } = SAMPLE_DATABASE;

const DATA_ACCESS_PERMISSION_INDEX = 0;
const DATA_MODEL_PERMISSION_INDEX = 3;
const DETAILS_PERMISSION_INDEX = 4;

describe("scenarios > admin > permissions > data management permissions", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  it("lets a non-admin edit the metadata of the one table they can manage (metabase#21762)", () => {
    cy.intercept("PUT", "/api/table/*").as("tableUpdate");
    cy.intercept(
      "GET",
      "/api/table/*/query_metadata?include_sensitive_fields=true&include_editable_data_model=true",
    ).as("tableMetadataFetch");

    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);
    // Change permission
    H.modifyPermission("All Users", DATA_ACCESS_PERMISSION_INDEX, "Granular");
    H.modifyPermission("Orders", DATA_MODEL_PERMISSION_INDEX, "Yes");

    savePermissionsGraph();

    // Assert the permission has changed
    H.assertPermissionForItem("Orders", DATA_MODEL_PERMISSION_INDEX, "Yes");

    // Check limited access as a non-admin user
    cy.signInAsNormalUser();
    cy.visit("/");

    // Go to the admin settings
    H.goToAdmin();

    // Assert the Data Model page state
    cy.findByTestId("admin-navbar").findByText("Table Metadata");
    H.DataModel.TablePicker.getTable("Orders").click();
    cy.wait("@tableMetadataFetch");

    // Update the table name
    H.DataModel.TableSection.getNameInput()
      .should("have.value", "Orders")
      .clear()
      .should("have.value", "")
      .type("Changed Name")
      .blur();
    cy.wait("@tableUpdate");
    cy.wait("@tableMetadataFetch");

    H.undoToast().should("contain.text", "Table name updated");

    // Update the table visibility
    H.DataModel.TablePicker.getTable("Changed Name")
      .button("Hide table")
      .click();
    cy.wait("@tableUpdate");
    H.DataModel.TablePicker.getTable("Changed Name")
      .button("Hide table")
      .should("not.exist");
    H.DataModel.TablePicker.getTable("Changed Name")
      .button("Unhide table")
      .should("be.visible");

    cy.log(
      "the key of the People table, which the user cannot manage, is not offered as the target of Orders.USER_ID",
    );
    H.DataModel.visit({
      databaseId: SAMPLE_DB_ID,
      schemaId: SAMPLE_DB_SCHEMA_ID,
      tableId: ORDERS_ID,
      fieldId: ORDERS.USER_ID,
    });
    H.DataModel.FieldSection.getSemanticTypeFkTarget()
      .should("have.attr", "placeholder", "Field access denied")
      .and("have.value", "");
  });

  it("lets database managers open database details but not delete a database (metabase#22293)", () => {
    // As an admin, grant database details permissions to all users
    cy.visit(`/admin/permissions/data/database/${SAMPLE_DB_ID}`);
    H.modifyPermission("All Users", DETAILS_PERMISSION_INDEX, "Yes");

    savePermissionsGraph();

    H.assertPermissionForItem("All Users", DETAILS_PERMISSION_INDEX, "Yes");

    // Normal user should now have the ability to manage databases
    cy.signInAsNormalUser();

    cy.visit("/");
    H.goToAdmin();

    cy.location("pathname").should("eq", "/admin/databases");

    cy.findByRole("link", { name: /Sample Database/ }).click();

    cy.findByTestId("database-connection-info-section")
      .button("Sync database schema")
      .should("exist");

    cy.request({
      method: "DELETE",
      url: `/api/database/${SAMPLE_DB_ID}`,
      failOnStatusCode: false,
    }).then(({ status }) => {
      expect(status).to.eq(403);
    });
  });
});

function savePermissionsGraph() {
  cy.button("Save changes").click();
  H.modal().within(() => {
    cy.findByText("Save permissions?");
    cy.findByText("Are you sure you want to do this?");
    cy.button("Yes").click();
  });
}
