import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import type { CardId, DashboardId } from "metabase-types/api";

import { navigateToEntitySelectionStep } from "../sdk-iframe-embedding-setup/helpers";

const { H } = cy;
const { ORDERS_ID } = SAMPLE_DATABASE;

describe(
  "scenarios > embedding > sdk iframe embedding > custom visualizations",
  { tags: "@EE" },
  () => {
    beforeEach(() => {
      H.prepareSdkIframeEmbedTest({ withToken: "bleeding-edge" });

      cy.log("Turn on the prereqs for custom visualizations");
      cy.request("PUT", "/api/setting", {
        "csp-img-enabled": true, // csp-img is required to enable custom-viz
        "custom-viz-enabled": true,
      });

      cy.log("Upload the demo-viz custom visualization plugin");
      H.addCustomVizPlugin(H.CUSTOM_VIZ_FIXTURE_TGZ);

      cy.log("Create a question that targets the demo-viz custom display");
      // demo-viz expects exactly one row with one numeric column.
      H.createQuestion({
        name: "Custom Viz EAJS Question",
        query: {
          "source-table": ORDERS_ID,
          aggregation: [["count"]],
        },
        display: H.CUSTOM_VIZ_DISPLAY,
      }).then(({ body: question }) => {
        cy.wrap(question.id).as("questionId");
      });

      cy.log(
        "Sign out so the donor request is anonymous and must pass the Sec-Fetch gate instead of the session-auth bypass",
      );
      cy.signOut();
    });

    it("renders the custom visualization when allowedCustomVisualizations includes the display, and falls back to the default display when the allowlist is not set", () => {
      cy.log(
        "EAJS has no eval-permissive page CSP, so the plugin sandbox loads the hosted donor document",
      );
      cy.intercept("GET", "**/api/ee/browser-sandboxing/sandbox-host*").as(
        "getSandboxHost",
      );

      cy.get<CardId>("@questionId").then((questionId) => {
        const allowlistedFrame = H.loadSdkIframeEmbedTestPage({
          elements: [
            {
              component: "metabase-question",
              attributes: { questionId },
            },
          ],
          metabaseConfig: {
            allowedCustomVisualizations: [H.CUSTOM_VIZ_DISPLAY],
          },
        });

        cy.wait("@getCardQuery");

        cy.log("The sandbox loads the donor document as its iframe src");
        cy.wait("@getSandboxHost").its("response.statusCode").should("eq", 200);

        allowlistedFrame.within(() => {
          cy.findByText("Custom viz rendered successfully").should(
            "be.visible",
          );
        });

        cy.log("Without the allowlist, the question uses its default display");
        const defaultFrame = H.loadSdkIframeEmbedTestPage({
          elements: [
            {
              component: "metabase-question",
              attributes: { questionId },
            },
          ],
        });

        cy.wait("@getCardQuery");

        defaultFrame.within(() => {
          // The count question renders with its sensible default (a scalar)
          // when the custom viz is not allowlisted.
          cy.findByTestId("scalar-container").should("be.visible");
          cy.findByText("Custom viz rendered successfully").should("not.exist");
        });
      });
    });
  },
);

describe(
  "scenarios > embedding > sdk iframe embedding > custom visualizations in guest embeds",
  { tags: "@EE" },
  () => {
    beforeEach(() => {
      H.prepareGuestEmbedSdkIframeEmbedTest({
        onPrepare: () => {
          cy.request("PUT", "/api/setting", {
            "csp-img-enabled": true, // csp-img is required to enable custom-viz
            "custom-viz-enabled": true,
          });
          H.addCustomVizPlugin(H.CUSTOM_VIZ_FIXTURE_TGZ);

          // demo-viz expects exactly one row with one numeric column.
          H.createQuestionAndDashboard({
            questionDetails: {
              name: "Custom Viz Guest Question",
              query: {
                "source-table": ORDERS_ID,
                aggregation: [["count"]],
              },
              display: H.CUSTOM_VIZ_DISPLAY,
              enable_embedding: true,
              embedding_type: "guest-embed",
            },
            dashboardDetails: {
              name: "Custom Viz Guest Dashboard",
              enable_embedding: true,
              embedding_type: "guest-embed",
            },
          }).then(({ body: { dashboard_id }, questionId }) => {
            cy.wrap(dashboard_id).as("dashboardId");
            cy.wrap(questionId).as("questionId");
          });
        },
      });
    });

    it("renders the custom visualization of a question signed in the token, and falls back to the default display when the allowlist is not set", () => {
      cy.intercept("GET", "/api/ee/custom-viz-plugin/**").as("pluginRequest");

      cy.get<CardId>("@questionId").then(async (questionId) => {
        const token = await H.getSignedJwtForResource({
          resourceId: questionId,
          resourceType: "question",
        });
        const elements = [
          { component: "metabase-question" as const, attributes: { token } },
        ];

        H.loadSdkIframeEmbedTestPage({
          elements,
          metabaseConfig: {
            isGuest: true,
            allowedCustomVisualizations: [H.CUSTOM_VIZ_DISPLAY],
          },
        }).within(() => {
          cy.findByText("Custom viz rendered successfully").should(
            "be.visible",
          );
        });

        cy.log(
          "The plugin list is served as JSON and the bundle as plain text",
        );
        cy.get("@pluginRequest.all").each(
          (interception: {
            request: { url: string };
            response?: { headers: object };
          }) => {
            const isBundle = interception.request.url.includes("/bundle");
            expect(interception.response?.headers)
              .to.have.property("content-type")
              .that.includes(isBundle ? "text/plain" : "application/json");
          },
        );

        H.loadSdkIframeEmbedTestPage({
          elements,
          metabaseConfig: { isGuest: true },
        }).within(() => {
          cy.findByTestId("scalar-container").should("be.visible");
          cy.findByText("Custom viz rendered successfully").should("not.exist");
        });
      });
    });

    it("renders the custom visualization of a card on a dashboard signed in the token", () => {
      cy.get<DashboardId>("@dashboardId").then(async (dashboardId) => {
        const token = await H.getSignedJwtForResource({
          resourceId: dashboardId,
          resourceType: "dashboard",
        });

        H.loadSdkIframeEmbedTestPage({
          elements: [
            { component: "metabase-dashboard", attributes: { token } },
          ],
          metabaseConfig: {
            isGuest: true,
            allowedCustomVisualizations: [H.CUSTOM_VIZ_DISPLAY],
          },
        }).within(() => {
          cy.findByText("Custom viz rendered successfully").should(
            "be.visible",
          );
        });
      });
    });

    it("renders the custom visualization when the token has to be refreshed first", () => {
      cy.intercept("GET", "/api/ee/custom-viz-plugin/**").as("pluginRequest");

      cy.get<CardId>("@questionId").then(async (questionId) => {
        const expiredToken = await H.getSignedJwtForResource({
          resourceId: questionId,
          resourceType: "question",
          expirationMinutes: -1,
        });
        const freshToken = await H.getSignedJwtForResource({
          resourceId: questionId,
          resourceType: "question",
        });
        cy.intercept(
          { method: "POST", pathname: "/api/mock-guest-token-provider" },
          { jwt: freshToken },
        );

        H.loadSdkIframeEmbedTestPage({
          elements: [
            {
              component: "metabase-question",
              attributes: { token: expiredToken },
            },
          ],
          metabaseConfig: {
            isGuest: true,
            guestEmbedProviderUri: "/api/mock-guest-token-provider",
            allowedCustomVisualizations: [H.CUSTOM_VIZ_DISPLAY],
          },
        }).within(() => {
          cy.findByText("Custom viz rendered successfully").should(
            "be.visible",
          );
        });

        cy.get("@pluginRequest.all").each(
          (interception: { request: { url: string } }) => {
            expect(interception.request.url).to.include(freshToken);
          },
        );
      });
    });

    it("renders the custom visualization of an unpublished dashboard in the embed wizard's preview", () => {
      cy.signInAsAdmin();
      cy.get<DashboardId>("@dashboardId").then((dashboardId) => {
        cy.request("PUT", `/api/dashboard/${dashboardId}`, {
          enable_embedding: false,
        });
      });

      navigateToEntitySelectionStep({
        experience: "dashboard",
        resourceName: "Custom Viz Guest Dashboard",
        preselectGuest: true,
      });

      H.getSimpleEmbedIframeContent()
        .findByText("Custom viz rendered successfully")
        .should("be.visible");
    });
  },
);
