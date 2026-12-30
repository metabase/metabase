const { H } = cy;
import {
  ORDERS_DASHBOARD_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import { adminAppLinkText } from "e2e/support/helpers";

const SETTINGS_INDEX = 0;
const MONITORING_INDEX = 1;

describe("scenarios > admin > permissions > application", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
  });

  describe("default permissions", () => {
    it("gives ability to create dashboard subscriptions and question alerts, but not to access monitoring tools", () => {
      H.setupSMTP();
      cy.signInAsNormalUser();

      cy.log("Set up a dashboard subscription");
      H.visitDashboard(ORDERS_DASHBOARD_ID);
      H.toggleDashboardSubscriptionsSidebar();
      H.sidebar().findByText("Email this dashboard").should("exist");

      cy.log("Create a question alert");
      H.visitQuestion(ORDERS_QUESTION_ID);
      cy.findByLabelText("Move, trash, and more…").click();
      H.popover().findByText("Create an alert").click();
      H.modal().findByText("New alert").should("be.visible");

      cy.log("Monitoring tools are not accessible");
      cy.visit("/");
      H.getProfileLink().click();

      H.popover()
        .findByTestId("mode-switcher-profile-link")
        .should("be.visible");
      H.popover().findByText(adminAppLinkText).should("not.exist");

      cy.visit("/monitor/errors");
      H.main().findByText("Sorry, you don’t have permission to see that.");

      cy.visit("/monitor");
      H.main().findByText("Sorry, you don’t have permission to see that.");
    });
  });

  describe("monitoring permission", () => {
    describe("granted", () => {
      beforeEach(() => {
        cy.visit("/admin/permissions/application");

        H.modifyPermission("All Users", MONITORING_INDEX, "Yes");

        cy.button("Save changes").click();

        H.modal().within(() => {
          cy.findByText("Save permissions?");
          cy.findByText("Are you sure you want to do this?");
          cy.button("Yes").click();
        });

        cy.signInAsNormalUser();
      });

      it("allows accessing tools for non-admins", () => {
        cy.visit("/");
        H.getProfileLink().click();
        H.popover().findByText("Monitor").click();

        cy.log("Monitor tools smoke test");
        cy.location("pathname").should("eq", "/monitor/tasks/list");
        cy.findByRole("heading", {
          name: "Background tasks",
        });

        cy.findByTestId("monitor-nav").findByText("Erroring questions").click();
        cy.location("pathname").should("eq", "/monitor/errors");
        cy.findByTestId("monitor-main").findByText("Erroring questions");
      });
    });
  });

  describe("settings permission", () => {
    describe("granted", () => {
      beforeEach(() => {
        cy.visit("/admin/permissions/application");

        H.modifyPermission("All Users", SETTINGS_INDEX, "Yes");

        cy.button("Save changes").click();

        H.modal().within(() => {
          cy.findByText("Save permissions?");
          cy.findByText("Are you sure you want to do this?");
          cy.button("Yes").click();
        });

        cy.signInAsNormalUser();
      });

      it("allows editing settings as a non-admin user", () => {
        cy.visit("/admin/settings");
        cy.url().should("include", "/admin/settings/general");

        cy.findByTestId("admin-layout-content").within(() => {
          cy.findByLabelText("Site name")
            .should("be.visible")
            .clear()
            .type("NewName")
            .blur();
        });

        H.undoToast()
          .findByText(/changes saved/i)
          .should("be.visible");
      });
    });
  });
});
