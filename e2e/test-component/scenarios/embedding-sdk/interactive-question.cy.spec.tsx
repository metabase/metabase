const { H } = cy;
import { InteractiveQuestion } from "@metabase/embedding-sdk-react";

import { ORDERS_QUESTION_ID } from "e2e/support/cypress_sample_instance_data";
import { modal, popover, selectScheduleTime } from "e2e/support/helpers";
import { getSdkRoot } from "e2e/support/helpers/e2e-embedding-sdk-helpers";
import { mountSdkContent } from "e2e/support/helpers/embedding-sdk-component-testing/component-embedding-sdk-helpers";
import { restoreAndSignInAsAdminWithEmbeddingSdk } from "e2e/support/helpers/embedding-sdk-testing";
import { mockAuthProviderAndJwtSignIn } from "e2e/support/helpers/embedding-sdk-testing/embedding-sdk-helpers";

describe("scenarios > embedding-sdk > interactive-question", () => {
  beforeEach(() => {
    restoreAndSignInAsAdminWithEmbeddingSdk();

    H.createNativeQuestion(
      {
        name: "SQL Orders",
        native: { query: "select * from ORDERS limit 5" },
      },
      {
        wrapId: true,
        idAlias: "sqlQuestionId",
      },
    );
    cy.signOut();

    mockAuthProviderAndJwtSignIn();
  });

  it("should be able to drill SQL question (EMB-273)", () => {
    cy.get<number>("@sqlQuestionId").then((sqlQuestionId) => {
      mountSdkContent(
        <InteractiveQuestion questionId={sqlQuestionId} withParameters />,
      );
    });

    getSdkRoot().within(() => {
      cy.findByText("SQL Orders").should("be.visible");
      H.assertTableRowsCount(5);

      // Drill down to "See these Orders"
      cy.get("[data-dataset-index=0] > [data-column-id='PRODUCT_ID']")
        .should("have.text", "14")
        .click();
      H.popover().within(() => {
        cy.findByText("Filter by this value").should("be.visible");
        cy.button(">").click();
      });
      H.assertTableRowsCount(4);
    });
  });

  it("should be able to edit a native question with the QueryEditor", () => {
    cy.intercept("GET", "/api/database").as("schema");

    cy.get("@sqlQuestionId").then((sqlQuestionId) => {
      mountSdkContent(
        <InteractiveQuestion questionId={sqlQuestionId} withParameters />,
      );
    });

    getSdkRoot().within(() => {
      cy.findByText("SQL Orders").should("be.visible");
      H.assertTableRowsCount(5);

      cy.findByTestId("notebook-button").click();
      cy.findByTestId("native-query-editor").should("be.visible");
      cy.wait("@schema");

      H.NativeEditor.value().should("equal", "select * from ORDERS limit 5");
      cy.findByRole("textbox").should("be.visible").click();

      H.NativeEditor.type("{movetoend}{backspace}10");

      H.NativeEditor.clickOnRun();

      cy.button("Visualize").should("be.visible").click();

      H.assertTableRowsCount(10);
    });
  });

  it("should be able to create a native question with the QueryEditor", () => {
    cy.intercept("GET", "/api/database?can-query=true").as("schema");

    mountSdkContent(
      <InteractiveQuestion questionId="new-native" withParameters />,
    );

    getSdkRoot().within(() => {
      cy.findByTestId("native-query-editor")
        .should("be.visible")
        .find(".cm-placeholder")
        .should("be.visible");

      cy.wait("@schema");

      // Wait for the Sample database to auto-select
      cy.findByText("Sample Database").should("be.visible");

      H.NativeEditor.type("SELECT * from ORDERS LIMIT 10");

      H.NativeEditor.clickOnRun();

      cy.button("Visualize").should("be.visible").click();

      H.assertTableRowsCount(10);
    });
  });

  describe("alerts button", () => {
    beforeEach(() => {
      cy.signInAsAdmin();
      H.setupSMTP();
      cy.signOut();
    });

    it("should be able to create, edit, and delete alerts", () => {
      // The alerts modal stays in a null-render limbo until
      // /api/notification?card_id=... resolves and QuestionAlertListModal
      // picks "create-modal" vs "list-modal". On fetch (microtask resolution
      // + SDK JWT bootstrap) the click can land before the user-recipients
      // and channels queries have been issued; wait for the GET so the
      // create modal is rendered when we assert its heading.
      cy.intercept("GET", "/api/notification?card_id=*").as("listAlerts");

      cy.get<number>("@sqlQuestionId").then((sqlQuestionId) => {
        mountSdkContent(
          <InteractiveQuestion questionId={sqlQuestionId} withAlerts />,
        );
      });

      cy.log("alerts button is visible and clickable");
      getSdkRoot().button("Alerts").should("be.visible").click();

      cy.log("alerts modal is open");
      cy.wait("@listAlerts");
      selectScheduleTime();
      modal().within(() => {
        cy.findByRole("heading", { name: "New alert" }).should("be.visible");
        cy.button("Done").click();
      });
      modal().should("not.exist");

      cy.log("alerts list modal");
      getSdkRoot().button("Alerts").should("be.visible").click();
      modal().within(() => {
        cy.findByRole("heading", { name: "Edit alerts" }).should("be.visible");
        cy.findByText("Alert when this has results").should("be.visible");
        cy.findByText("admin@metabase.test").should("be.visible");
        cy.findByText("Check daily at 8:00 AM").should("be.visible").click();

        cy.findByRole("heading", { name: "Edit alert" }).should("be.visible");
        // The second input is a hidden input, so we need to ignore it.
        cy.findAllByDisplayValue("daily").first().click();
      });

      popover().findByRole("option", { name: "weekly" }).click();
      selectScheduleTime();
      modal().within(() => {
        cy.button("Save changes").click();
        cy.findByRole("heading", { name: "Edit alerts" }).should("be.visible");
        cy.findByText("Check on Monday at 8:00 AM").should("be.visible");
      });

      cy.log("delete the alert");
      modal().within(() => {
        cy.findByText("Check on Monday at 8:00 AM").realHover();
        cy.button("Delete this alert").click();

        cy.findByRole("heading", { name: "Delete this alert?" }).should(
          "be.visible",
        );
        cy.button("Delete it").click();
      });

      cy.log("the alert is deleted");
      getSdkRoot().button("Alerts").should("be.visible").click();
      modal().findByRole("heading", { name: "New alert" }).should("be.visible");
    });
  });

  describe("NavigationBackButton component", () => {
    it("should show NavigationBackButton after drilling and allow navigating back", () => {
      mountSdkContent(
        <InteractiveQuestion questionId={ORDERS_QUESTION_ID}>
          <InteractiveQuestion.NavigationBackButton />
          <InteractiveQuestion.Title />
          <InteractiveQuestion.QuestionVisualization />
        </InteractiveQuestion>,
      );

      getSdkRoot().within(() => {
        cy.findByText("Orders").should("be.visible");

        cy.log(
          "NavigationBackButton should not be visible initially (no navigation history)",
        );
        cy.findByText(/Back to/).should("not.exist");

        cy.log("Perform a drill on the first row's Product ID");
        H.tableInteractiveBody().findAllByText("14").first().click();
        H.popover().findByText("View this Product's Orders").click();

        cy.log("NavigationBackButton should now be visible");
        cy.findByText("Back to Orders").should("be.visible");

        cy.log("Click the back button to return to the original question");
        cy.findByText("Back to Orders").click();

        cy.log("Should be back at the original question");
        cy.findByText("Orders").should("be.visible");

        cy.log("NavigationBackButton should be hidden again");
        cy.findByText(/Back to/).should("not.exist");
      });
    });

    it("should show NavigationBackButton after drilling even with title=false (metabase#68556)", () => {
      mountSdkContent(
        <InteractiveQuestion questionId={ORDERS_QUESTION_ID} title={false} />,
      );

      getSdkRoot().within(() => {
        cy.log("Title should not be visible");
        cy.findByText("Orders").should("not.exist");

        cy.log("NavigationBackButton should not be visible initially");
        cy.findByText(/Back to/).should("not.exist");

        cy.log("Perform a drill on the first row's Product ID");
        H.tableInteractiveBody().findAllByText("14").first().click();
        H.popover().findByText("View this Product's Orders").click();

        cy.log("NavigationBackButton should be visible after drill");
        cy.findByText("Back to Orders").should("be.visible");

        cy.log("Click back");
        cy.findByText("Back to Orders").click();

        cy.log("NavigationBackButton should be hidden again");
        cy.findByText(/Back to/).should("not.exist");
      });
    });
  });
});
