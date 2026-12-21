import {
  ORDERS_COUNT_QUESTION_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import { embedModalEnableEmbedding } from "e2e/support/helpers";

import {
  assertDashboard,
  assertRecentItemName,
  getEmbedSidebar,
  getResourceSelectorButton,
  visitNewEmbedPage,
} from "./helpers";

const { H } = cy;

const suiteTitle =
  "scenarios > embedding > sdk iframe embed setup > select embed experience";

describe(suiteTitle, () => {
  beforeEach(() => {
    H.restore();
    H.resetSnowplow();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.enableTracking();

    H.updateSetting("enable-embedding-modular", true);
    H.setupAnthropicLlmProvider();

    cy.intercept("GET", "/api/dashboard/*").as("dashboard");
    cy.intercept("POST", "/api/card/*/query").as("cardQuery");
    cy.intercept("GET", "/api/activity/recents?context=selections*").as(
      "recentActivity",
    );
  });

  afterEach(() => {
    H.expectNoBadSnowplowEvents();
  });

  describe("select embed experiences with a non-empty activity log", () => {
    it("shows the most recent dashboard from the activity log by default", () => {
      const dashboardName = "Orders in a dashboard";

      visitNewEmbedPage();
      assertRecentItemName("dashboard", dashboardName);

      H.expectUnstructuredSnowplowEvent({ event: "embed_wizard_opened" });
      H.waitForSimpleEmbedIframesToLoad();

      getEmbedSidebar().within(() => {
        cy.findByLabelText("Guest").click();
      });
      embedModalEnableEmbedding();

      getEmbedSidebar().within(() => {
        cy.findByText("Select a dashboard to embed").should("be.visible");

        cy.log("a default dashboard is preselected");
        getResourceSelectorButton().should("contain", dashboardName);

        cy.findByText("Next").click();
      });

      H.expectUnstructuredSnowplowEvent({
        event: "embed_wizard_experience_completed",
        event_detail:
          "authType=guest-embed,experience=dashboard,isDefaultExperience=true",
      });

      H.expectUnstructuredSnowplowEvent({
        event: "embed_wizard_resource_selection_completed",
        event_detail: "isDefaultResource=true,experience=dashboard",
      });

      H.getSimpleEmbedIframeContent().within(() => {
        cy.log("dashboard title is visible");
        cy.findByText(dashboardName).should("be.visible");

        cy.log("dashboard card is visible");
        cy.findByText("Orders").should("be.visible");
      });
    });

    it("shows the most recent question from the activity log when selected", () => {
      const questionName = "Orders, Count";

      cy.log("go to a question to add to the activity log");
      H.visitQuestion(ORDERS_COUNT_QUESTION_ID);
      cy.wait("@cardQuery");

      visitNewEmbedPage();
      assertRecentItemName("card", questionName);
      H.expectUnstructuredSnowplowEvent({ event: "embed_wizard_opened" });

      getEmbedSidebar().within(() => {
        cy.findByLabelText("Guest").click();
      });
      embedModalEnableEmbedding();

      getEmbedSidebar().within(() => {
        cy.findByText("Chart").click();
        cy.findByText("Next").click();
      });

      H.expectUnstructuredSnowplowEvent({
        event: "embed_wizard_experience_completed",
        event_detail:
          "authType=guest-embed,experience=chart,isDefaultExperience=false",
      });

      H.getSimpleEmbedIframeContent().within(() => {
        cy.log("question title is visible");
        cy.findByText(questionName).should("be.visible");
      });
    });

    it("shows browser template when selected and can pick a collection", () => {
      visitNewEmbedPage();

      getEmbedSidebar().within(() => {
        cy.findByLabelText("Metabase account (SSO)").click();
      });

      embedModalEnableEmbedding();

      getEmbedSidebar().within(() => {
        cy.findByText("Browser").click();
        cy.findByText("Next").click();
      });

      H.expectUnstructuredSnowplowEvent({
        event: "embed_wizard_experience_completed",
        event_detail:
          "authType=sso,experience=browser,isDefaultExperience=false",
      });

      H.getSimpleEmbedIframeContent().within(() => {
        cy.log("collection is visible in breadcrumbs");
        cy.findByTestId("sdk-breadcrumbs")
          .findAllByText("Our analytics")
          .first()
          .should("be.visible");

        cy.log("collection is visible in browser");
        cy.findAllByText("Orders in a dashboard").should("be.visible");
      });

      cy.log("a different collection can be selected via the picker");
      getEmbedSidebar().within(() => {
        cy.findByText("Back").click();
        cy.findByText("Select initial collection").should("be.visible");
        getResourceSelectorButton().click();
      });

      H.entityPickerModal().within(() => {
        cy.findByText("Select initial collection").should("be.visible");

        cy.findByTestId("item-picker-level-0")
          .findByText("Our analytics")
          .click();
        cy.findByTestId("item-picker-level-1")
          .findByText("First collection")
          .click();
        cy.findByText("Select").click();
      });

      cy.log("button reflects the newly selected collection");
      getEmbedSidebar().within(() => {
        getResourceSelectorButton().should("contain", "First collection");
      });

      cy.log("collection is shown in the breadcrumbs and preview");
      H.getSimpleEmbedIframeContent().within(() => {
        cy.findByTestId("sdk-breadcrumbs")
          .findAllByText("First collection")
          .first()
          .should("be.visible");

        cy.findByText("Second collection").should("be.visible");
      });
    });
  });

  describe("select embed experiences with an empty activity log", () => {
    beforeEach(() => {
      cy.log("simulate an empty activity log");
      cy.intercept("GET", "/api/activity/recents?*", { recents: [] }).as(
        "emptyRecentItems",
      );

      // The embed wizard calls the search API to find recently created
      // dashboards. Without this, the snapshot's admin-owned dashboards
      // would be returned and selected as the default.
      cy.log("simulate that there are no recently created dashboards");
      cy.intercept("GET", "/api/search?*", { data: [], total: 0 }).as(
        "emptySearch",
      );
    });

    it("shows dashboard of id=1 when activity log is empty", () => {
      visitNewEmbedPage();
      assertDashboard({ id: 1, name: "Content with cobwebs" });
      cy.wait("@emptyRecentItems");

      cy.log("dashboard title and card of id=1 should be visible");

      H.waitForSimpleEmbedIframesToLoad();

      H.getSimpleEmbedIframeContent().within(() => {
        cy.findByText("Content with cobwebs").should("be.visible");
        cy.findByText("Dashboards without recent views").should("be.visible");
      });
    });
  });

  it("should show a fake loading indicator in embed preview", () => {
    cy.visit(`/question/${ORDERS_QUESTION_ID}`);

    H.openEmbedJsModal();

    cy.get("#iframe-embed-container")
      .findByTestId("preview-loading-indicator", { timeout: 20_000 })
      .should("be.visible");

    H.embedModalEnableEmbedding();

    cy.get("[data-iframe-loaded]", { timeout: 20_000 }).should(
      "have.length",
      1,
    );

    cy.findByTestId("preview-loading-indicator").should("not.exist");
  });

  it("should respect slow loading of recent dashboars and wait till loading complete", () => {
    cy.intercept("GET", "/api/activity/recents*", (req) => {
      req.on("response", (res) => {
        res.setThrottle(0.3); // Slow down the response
      });
    }).as("getRecents");

    visitNewEmbedPage();

    // The hub's "New embed" button sits in the nav and is clickable as soon as
    // the layout mounts, where the admin settings card it replaced only
    // appeared once that page had loaded its settings. That delay was giving
    // the throttled recents response a head start; without it the wizard is
    // still resolving when the assertions run.
    cy.wait("@getRecents");

    // Read the iframe body again on each retry: the preview can remount and
    // replace the iframe, and `within` would keep searching the old body.
    cy.get("iframe[data-metabase-embed]")
      .its("0.contentDocument.body")
      .should("contain.text", "Orders in a dashboard")
      .and("not.contain.text", "Content with cobwebs");
  });

  it("shows no-data block when example-dashboard-id points to an archived dashboard", () => {
    H.createDashboard({
      name: "Archived Dashboard",
    }).then(({ body: { id: dashboardId } }) => {
      H.archiveDashboard(dashboardId);

      cy.intercept("GET", "/api/session/properties", (req) => {
        req.continue((res) => {
          res.body["example-dashboard-id"] = dashboardId;
          res.send();
        });
      });
    });

    cy.intercept("GET", "/api/activity/recents*", {
      body: [],
    }).as("emptyRecentItems");

    visitNewEmbedPage({ waitForResource: false });

    getEmbedSidebar().within(() => {
      cy.findByLabelText("Metabase account (SSO)").click();
    });

    cy.wait("@emptyRecentItems");

    cy.findByAltText("No results").should("be.visible");
  });
});
