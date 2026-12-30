import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import type { CardId, DashboardId } from "metabase-types/api";

const { H } = cy;
const { ORDERS_ID } = SAMPLE_DATABASE;

describe(
  "scenarios > embedding > sdk iframe embedding > custom visualizations",
  { tags: "@EE" },
  () => {
    describe("signed-in embeds", () => {
      beforeEach(() => {
        H.prepareSdkIframeEmbedTest({ withToken: "bleeding-edge" });

        enableAndUploadCustomViz();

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
          cy.wait("@getSandboxHost")
            .its("response.statusCode")
            .should("eq", 200);

          allowlistedFrame.within(() => {
            cy.findByText("Custom viz rendered successfully").should(
              "be.visible",
            );
          });

          cy.log(
            "Without the allowlist, the question uses its default display",
          );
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
            cy.findByText("Custom viz rendered successfully").should(
              "not.exist",
            );
          });
        });
      });
    });

    describe("guest embeds", () => {
      beforeEach(() => {
        H.prepareGuestEmbedSdkIframeEmbedTest({
          onPrepare: () => {
            enableAndUploadCustomViz();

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
            }).then(({ body: { dashboard_id } }) => {
              cy.wrap(dashboard_id).as("dashboardId");
            });
          },
        });
      });

      it("renders the custom visualization on a guest dashboard when the page allows it, and falls back to the default visualization when it doesn't", () => {
        cy.get<DashboardId>("@dashboardId").then(async (dashboardId) => {
          const token = await H.getSignedJwtForResource({
            resourceId: dashboardId,
            resourceType: "dashboard",
          });
          const elements = [
            { component: "metabase-dashboard" as const, attributes: { token } },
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

          cy.log("On a page that doesn't allow it, the default shows");
          H.loadSdkIframeEmbedTestPage({
            elements,
            metabaseConfig: { isGuest: true },
          }).within(() => {
            // A dashboard card falls back to a table, not a scalar.
            cy.findByTestId("table-root").should("be.visible");
            cy.findByText("Custom viz rendered successfully").should(
              "not.exist",
            );
          });
        });
      });
    });
  },
);

function enableAndUploadCustomViz() {
  cy.log("Turn on the prereqs for custom visualizations");
  cy.request("PUT", "/api/setting", {
    "csp-img-enabled": true, // csp-img is required to enable custom-viz
    "custom-viz-enabled": true,
  });

  cy.log("Upload the demo-viz custom visualization plugin");
  H.addCustomVizPlugin(H.CUSTOM_VIZ_FIXTURE_TGZ);
}
