const { H } = cy;
import { ORDERS_DASHBOARD_ID } from "e2e/support/cypress_sample_instance_data";

describe("scenarios > dashboard > print", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  afterEach(() => {
    H.resetEmulatedMedia();
  });

  it("should not print the main navbar beside the dashboard (metabase#47483)", () => {
    H.visitDashboard(ORDERS_DASHBOARD_ID);
    H.navigationSidebar().should("be.visible");

    H.emulatePrintMedia();
    H.navigationSidebar().should("not.be.visible");
    H.getDashboardCard().should("be.visible");

    H.resetEmulatedMedia();
    H.navigationSidebar().should("be.visible");
  });
});
