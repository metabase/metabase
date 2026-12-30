import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  JWT_SHARED_SECRET,
  embedModalEnableEmbedding,
  entityPickerModal,
} from "e2e/support/helpers";
import { enableJwtAuth } from "e2e/support/helpers/e2e-jwt-helpers";

import {
  codeBlock,
  getEmbedSidebar,
  navigateToEmbedOptionsStep,
  visitNewEmbedPage,
} from "./helpers";

const { H } = cy;

const { ORDERS_ID } = SAMPLE_DATABASE;

const DASHBOARD_NAME = "Dashboard with Parameters";
const DASHBOARD_PARAMETERS = [
  {
    name: "ID",
    slug: "id",
    id: "11111111",
    type: "id",
  },
  {
    name: "Product ID",
    slug: "product_id",
    id: "22222222",
    type: "id",
  },
];

const FIRST_QUESTION_NAME = "Question With Params 1";
const SECOND_QUESTION_NAME = "Question With Params 2";

const setupGuestEmbedContent = () => {
  H.createQuestionAndDashboard({
    questionDetails: {
      name: "Orders table",
      query: { "source-table": ORDERS_ID },
    },
    dashboardDetails: {
      name: DASHBOARD_NAME,
      parameters: DASHBOARD_PARAMETERS,
    },
  }).then(({ body: card }) => {
    cy.wrap(card.dashboard_id).as("dashboardId");
  });

  H.createNativeQuestion(
    {
      name: FIRST_QUESTION_NAME,
      native: {
        query: "select {{text}}",
        "template-tags": {
          text: {
            id: "abc-123",
            name: "text",
            "display-name": "Text",
            type: "text",
            default: null,
          },
        },
      },
      enable_embedding: false,
    },
    {
      wrapId: true,
      idAlias: "question1Id",
    },
  );

  H.createNativeQuestion(
    {
      name: SECOND_QUESTION_NAME,
      native: {
        query: "select {{text}}",
        "template-tags": {
          text1: {
            id: "abc-123",
            name: "text1",
            "display-name": "Text1",
            type: "text",
            default: null,
            required: true,
          },
          text2: {
            id: "abc-456",
            name: "text2",
            "display-name": "Text2",
            type: "text",
            default: null,
            required: false,
          },
        },
      },
      enable_embedding: true,
      embedding_params: {
        text1: "enabled",
        state2: "disabled",
      },
    },
    {
      wrapId: true,
      idAlias: "question2Id",
    },
  );
};

describe("scenarios > embedding > sdk iframe embed setup > guest-embed", () => {
  describe("OSS", { tags: "@OSS" }, () => {
    beforeEach(() => {
      H.restore();
      H.resetSnowplow();
      cy.signInAsAdmin();
      H.enableTracking();

      H.updateSetting("embedding-secret-key", JWT_SHARED_SECRET);

      setupGuestEmbedContent();
    });

    afterEach(() => {
      H.expectNoBadSnowplowEvents();
    });

    describe("Happy path", () => {
      it("Navigates through the guest-embed flow for a question and opens its embed page", () => {
        cy.intercept("GET", "api/preview_embed/card/*").as("previewEmbed");
        visitNewEmbedPage();

        H.expectUnstructuredSnowplowEvent({ event: "embed_wizard_opened" });

        H.waitForSimpleEmbedIframesToLoad();

        // Combined experience + resource step
        getEmbedSidebar().within(() => {
          cy.findByLabelText("Guest").should("be.visible").should("be.checked");

          ["Metabase account (SSO)", "Exploration", "Browser"].forEach(
            (label) => {
              cy.findByLabelText(label).should("be.disabled");
            },
          );

          cy.findByTestId("upsell-card").should("be.visible");

          cy.findByText("Chart").click();

          cy.findByTestId("embed-browse-entity-button").click();
        });

        H.entityPickerModal().within(() => {
          cy.findByText("Select a chart").should("be.visible");
          cy.findByTestId("item-picker-level-0")
            .findByText("Our analytics")
            .click();
          cy.findByText(FIRST_QUESTION_NAME).click();
        });

        getEmbedSidebar().within(() => {
          cy.findByText("Next").click();
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_experience_completed",
          event_detail:
            "authType=guest-embed,experience=chart,isDefaultExperience=false",
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_resource_selection_completed",
          event_detail: "isDefaultResource=false,experience=chart",
        });

        // Options step
        cy.findByLabelText("Allow people to drill through on data points")
          .scrollIntoView()
          .should("be.visible")
          .should("be.disabled");
        cy.findByLabelText("Allow downloads")
          .scrollIntoView()
          .should("be.visible")
          .should("be.disabled")
          .should("be.checked");
        cy.findByLabelText("Allow people to save new questions")
          .scrollIntoView()
          .should("be.visible")
          .should("be.disabled");

        [
          "Allow people to drill through on data points",
          "Allow downloads",
          "Allow people to save new questions",
        ].forEach((label) => {
          cy.findByLabelText(label).should("be.disabled");
        });

        cy.findByTestId("upsell-card").should("exist");

        H.setEmbeddingParameter("Text", "Locked");
        cy.findAllByTestId("parameter-widget")
          .find("input")
          .type("Foo Bar Baz");

        H.getSimpleEmbedIframeContent()
          .findByTestId("embedding-footer")
          .should("be.visible");

        H.getSimpleEmbedIframeContent()
          .findByTestId("question-download-widget-button")
          .should("have.css", "background-color", "rgb(255, 255, 255)");

        getEmbedSidebar().within(() => {
          cy.findByTestId("appearance-section").within(() => {
            cy.findByText("Dark").click();
          });
        });

        H.getSimpleEmbedIframeContent()
          .findByTestId("question-download-widget-button")
          .should("have.css", "background-color", "rgb(12, 28, 39)");

        H.publishChanges("card");
        cy.button("Unpublish").should("be.visible");

        H.getSimpleEmbedIframeContent().within(() => {
          cy.findByText("Foo Bar Baz").should("be.visible");
        });

        getEmbedSidebar().within(() => {
          cy.findByText("Get code").click();
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_options_completed",
          event_detail:
            'settings=custom,experience=chart,guestEmbedEnabled=true,guestEmbedType=guest-embed,authType=guest-embed,drills=false,withDownloads=true,withAlerts=false,withTitle=true,isSaveEnabled=false,params={"disabled":0,"locked":1,"enabled":0},theme=default',
        });

        // Get code step
        getEmbedSidebar().within(() => {
          codeBlock()
            .invoke("text")
            .should("match", /"theme":\s*\{\s*"preset":\s*"dark"\s*},/);

          cy.findAllByText(/Copy code/)
            .first()
            .click();
        });

        cy.log(
          'Embed preview requests should not have "X-Metabase-Client" header (EMB-945)',
        );
        cy.wait("@previewEmbed").then(({ request }) => {
          expect(request?.headers?.["x-metabase-embedded-preview"]).to.equal(
            "true",
          );
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_code_copied",
          event_detail:
            "experience=chart,snippetType=frontend,guestEmbedEnabled=true,guestEmbedType=guest-embed,authSubType=none",
        });

        getEmbedSidebar().within(() => {
          codeBlock().should("contain", 'token="YOUR_SIGNED_EMBED_TOKEN"');
        });
        cy.get<number>("@question1Id").then((questionId) => {
          cy.wrap(
            H.getSignedJwtForResource({
              resourceId: questionId,
              resourceType: "question",
              params: { text: "Foo Bar Baz" },
            }),
          ).as("guestEmbedToken");
        });

        cy.get<string>("@guestEmbedToken").then((token) => {
          const frame = H.loadSdkIframeEmbedTestPage({
            metabaseConfig: { isGuest: true },
            elements: [
              {
                component: "metabase-question",
                attributes: {
                  token,
                },
              },
            ],
          });

          frame.within(() => {
            cy.findByText("Foo Bar Baz").should("be.visible");

            cy.findByTestId("embedding-footer").should("be.visible");
          });
        });
      });
    });
  });

  describe("EE", () => {
    beforeEach(() => {
      H.restore();
      H.resetSnowplow();
      cy.signInAsAdmin();
      H.activateToken("pro-self-hosted");
      H.enableTracking();

      H.updateSetting("embedding-secret-key", JWT_SHARED_SECRET);

      setupGuestEmbedContent();
    });

    afterEach(() => {
      H.expectNoBadSnowplowEvents();
    });

    describe("Happy path", () => {
      it("Navigates through the guest-embed flow for a question and opens its embed page", () => {
        cy.intercept("GET", "api/preview_embed/card/*").as("previewEmbed");
        visitNewEmbedPage();

        H.expectUnstructuredSnowplowEvent({ event: "embed_wizard_opened" });

        H.waitForSimpleEmbedIframesToLoad();

        getEmbedSidebar().within(() => {
          cy.findByLabelText("Guest").click();
        });
        embedModalEnableEmbedding();

        // Combined experience + resource step
        getEmbedSidebar().within(() => {
          cy.findByLabelText("Guest").should("be.visible").should("be.checked");

          cy.findByTestId("upsell-card").should("not.exist");

          cy.findByText("Chart").click();

          cy.findByTestId("embed-browse-entity-button").click();
        });

        H.entityPickerModal().within(() => {
          cy.findByTestId("item-picker-level-0")
            .findByText("Our analytics")
            .click();

          cy.findByText("Select a chart").should("be.visible");
          cy.findByText(FIRST_QUESTION_NAME).click();
        });

        getEmbedSidebar().within(() => {
          cy.findByText("Next").click();
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_experience_completed",
          event_detail:
            "authType=guest-embed,experience=chart,isDefaultExperience=false",
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_resource_selection_completed",
          event_detail: "isDefaultResource=false,experience=chart",
        });

        // Options step
        cy.findByLabelText("Guest").should("not.exist");
        cy.findByLabelText("Allow people to drill through on data points")
          .should("be.visible")
          .should("be.disabled");
        cy.findByLabelText("Allow downloads")
          .should("be.visible")
          .should("not.be.disabled")
          .should("not.be.checked");
        cy.findByLabelText("Allow people to save new questions")
          .should("be.visible")
          .should("be.disabled");

        getEmbedSidebar()
          .findByTestId("behavior-docs-link")
          .should("be.visible");
        getEmbedSidebar()
          .findByTestId("behavior-docs-link")
          .should("have.attr", "href")
          .and("include", "embedding/guest-embedding");

        H.setEmbeddingParameter("Text", "Locked");
        cy.findAllByTestId("parameter-widget")
          .find("input")
          .type("Foo Bar Baz");

        getEmbedSidebar().within(() => {
          cy.findByTestId("upsell-card").should("not.exist");
        });

        H.publishChanges("card");
        cy.button("Unpublish").should("be.visible");

        H.getSimpleEmbedIframeContent().within(() => {
          cy.findByText("Foo Bar Baz").should("be.visible");
        });

        H.getSimpleEmbedIframeContent()
          .findByTestId("embedding-footer")
          .should("not.exist");

        getEmbedSidebar().within(() => {
          cy.findByText("Get code").click();
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_options_completed",
          event_detail:
            'settings=custom,experience=chart,guestEmbedEnabled=true,guestEmbedType=guest-embed,authType=guest-embed,drills=false,withDownloads=false,withAlerts=false,withTitle=true,isSaveEnabled=false,params={"disabled":0,"locked":1,"enabled":0},theme=default',
        });

        // Get code step
        getEmbedSidebar().within(() => {
          codeBlock().should("exist");
          cy.findByTestId("publish-guest-embed-link").should("not.exist");
        });

        cy.log(
          'Embed preview requests should not have "X-Metabase-Client" header (EMB-945)',
        );
        cy.wait("@previewEmbed").then(({ request }) => {
          expect(request?.headers?.["x-metabase-embedded-preview"]).to.equal(
            "true",
          );
        });

        H.unpublishChanges("card");

        getEmbedSidebar().within(() => {
          cy.findByTestId("publish-guest-embed-link").should("be.visible");

          cy.findByText(/Copy code/).should("not.exist");
        });

        H.publishChanges("card");

        getEmbedSidebar().within(() => {
          cy.findByTestId("publish-guest-embed-link").should("not.exist");
        });

        getEmbedSidebar().within(() => {
          cy.findAllByText(/Copy code/)
            .first()
            .click();
        });

        H.expectUnstructuredSnowplowEvent({
          event: "embed_wizard_code_copied",
          event_detail:
            "experience=chart,snippetType=frontend,guestEmbedEnabled=true,guestEmbedType=guest-embed,authSubType=none",
        });

        getEmbedSidebar().within(() => {
          codeBlock().should("contain", 'token="YOUR_SIGNED_EMBED_TOKEN"');
        });
        cy.get<number>("@question1Id").then((questionId) => {
          cy.wrap(
            H.getSignedJwtForResource({
              resourceId: questionId,
              resourceType: "question",
              params: { text: "Foo Bar Baz" },
            }),
          ).as("guestEmbedToken");
        });

        cy.get<string>("@guestEmbedToken").then((token) => {
          const frame = H.loadSdkIframeEmbedTestPage({
            metabaseConfig: { isGuest: true },
            elements: [
              {
                component: "metabase-question",
                attributes: {
                  token,
                },
              },
            ],
          });

          frame.within(() => {
            cy.findByText("Foo Bar Baz").should("be.visible");

            cy.findByTestId("embedding-footer").should("not.exist");
          });
        });
      });

      it("Properly re-initializes embedding parameters and Guest Embed navbar", () => {
        cy.get("@question1Id").then((questionId) => {
          cy.request("PUT", `/api/card/${questionId}`, {
            enable_embedding: true,
          });

          navigateToEmbedOptionsStep({
            experience: "chart",
            resourceName: FIRST_QUESTION_NAME,
            preselectGuest: true,
          });

          cy.button("Unpublish").should("be.visible");

          H.assertEmbeddingParameter("Text", "Disabled");

          getEmbedSidebar().within(() => {
            cy.findByText("Back").click();

            cy.findByTestId("embed-browse-entity-button").click();
          });

          entityPickerModal().within(() => {
            cy.findByTestId("item-picker-level-0")
              .findByText("Our analytics")
              .click();
            cy.findAllByText(SECOND_QUESTION_NAME).first().click();
          });

          getEmbedSidebar().within(() => {
            cy.findByText("Next").click();
          });

          cy.button("Unpublish").should("be.visible");

          H.assertEmbeddingParameter("Text1", "Editable");

          H.assertEmbeddingParameter("Text2", "Disabled");

          H.setEmbeddingParameter("Text1", "Locked");

          cy.button("Publish changes").should("be.visible");

          getEmbedSidebar().within(() => {
            cy.findByText("Back").click();

            cy.findByTestId("embed-browse-entity-button").click();
          });

          entityPickerModal().within(() => {
            cy.findByTestId("item-picker-level-0")
              .findByText("Our analytics")
              .click();
            cy.findAllByText(FIRST_QUESTION_NAME).first().click();
          });

          getEmbedSidebar().within(() => {
            cy.findByText("Next").click();
          });

          cy.button("Unpublish").should("be.visible");

          H.assertEmbeddingParameter("Text", "Disabled");
        });
      });

      it("Properly adjusts EmbedJS options when switching between guest/sso modes for a Dashboard", () => {
        cy.get("@dashboardId").then((dashboardId) => {
          cy.request("PUT", `/api/dashboard/${dashboardId}`, {
            enable_embedding: true,
          });

          enableJwtAuth();

          navigateToEmbedOptionsStep({
            experience: "dashboard",
            resourceName: DASHBOARD_NAME,
            preselectGuest: true,
          });

          getEmbedSidebar().within(() => {
            cy.findByLabelText("Guest").should("not.exist");
          });

          H.setEmbeddingParameter("Product ID", "Locked");

          getEmbedSidebar().within(() => {
            cy.findByText("Get code").click();

            codeBlock().first().should("contain", "token=");

            codeBlock().first().should("not.contain", "dashboard-id=");
            codeBlock().first().should("not.contain", "hidden-parameters=");
            codeBlock().first().should("not.contain", "locked-parameters=");

            cy.findByText("Back").click();
            cy.findByText("Back").click();

            cy.findByLabelText("Guest")
              .should("be.visible")
              .should("be.checked");

            cy.findByLabelText("Metabase account (SSO)").click();
          });

          embedModalEnableEmbedding();

          getEmbedSidebar().within(() => {
            cy.findByText("Next").click();
            cy.findByText("Get code").click();

            codeBlock().first().should("contain", "dashboard-id=");

            // hiddenParameters is reset to [] when switching from guest to SSO mode,
            // so hidden-parameters= should not appear in the code.
            codeBlock().first().should("not.contain", "hidden-parameters=");

            codeBlock().first().should("not.contain", "token=");
            codeBlock().first().should("not.contain", "locked-parameters=");
          });
        });
      });
    });
  });

  describe("EE custom visualizations", { tags: "@EE" }, () => {
    const CUSTOM_VIZ_DASHBOARD_NAME = "Custom viz guest dashboard";
    const CUSTOM_VIZ_RENDERED_TEXT = "Custom viz rendered successfully";

    beforeEach(() => {
      H.restore();
      cy.signInAsAdmin();
      H.activateToken("bleeding-edge");
      H.updateSetting("embedding-secret-key", JWT_SHARED_SECRET);

      cy.request("PUT", "/api/setting", {
        "csp-img-enabled": true, // csp-img is required to enable custom-viz
        "custom-viz-enabled": true,
      });
      H.addCustomVizPlugin(H.CUSTOM_VIZ_FIXTURE_TGZ);

      // demo-viz expects exactly one row with one numeric column
      H.createQuestionAndDashboard({
        questionDetails: {
          name: "Custom viz question",
          query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
          display: H.CUSTOM_VIZ_DISPLAY,
        },
        dashboardDetails: { name: CUSTOM_VIZ_DASHBOARD_NAME },
      }).then(({ body: card }) => {
        cy.wrap(card.dashboard_id).as("dashboardId");
      });
    });

    it("draws the custom visualization in the preview of an unpublished guest dashboard and on a page that uses the generated allowlist", () => {
      navigateToEmbedOptionsStep({
        experience: "dashboard",
        resourceName: CUSTOM_VIZ_DASHBOARD_NAME,
        preselectGuest: true,
      });

      cy.log("The dashboard is not published, and the preview draws the chart");
      H.getSimpleEmbedIframeContent().within(() => {
        cy.findByText(CUSTOM_VIZ_RENDERED_TEXT).should("be.visible");
      });

      H.publishChanges("dashboard");
      getEmbedSidebar().within(() => {
        cy.findByText("Get code").click();
        codeBlock().first().should("contain", "allowedCustomVisualizations");
        codeBlock()
          .first()
          .invoke("text")
          .then((code) => {
            const [, config] =
              code.match(/defineMetabaseConfig\((\{.*?\})\);/s) ?? [];
            cy.wrap(JSON.parse(config)).as("generatedConfig");
          });
      });

      cy.log("Use the generated allowlist on a page, with a real token");
      cy.get<number>("@dashboardId").then((dashboardId) => {
        cy.wrap(
          H.getSignedJwtForResource({
            resourceId: dashboardId,
            resourceType: "dashboard",
          }),
        ).as("guestEmbedToken");
      });

      cy.get<string>("@guestEmbedToken").then((token) => {
        cy.get<{
          allowedCustomVisualizations: `custom:${string}`[];
        }>("@generatedConfig").then(({ allowedCustomVisualizations }) => {
          expect(allowedCustomVisualizations).to.deep.equal([
            H.CUSTOM_VIZ_DISPLAY,
          ]);

          const frame = H.loadSdkIframeEmbedTestPage({
            metabaseConfig: { isGuest: true, allowedCustomVisualizations },
            elements: [
              { component: "metabase-dashboard", attributes: { token } },
            ],
          });

          frame.within(() => {
            cy.findByText(CUSTOM_VIZ_RENDERED_TEXT).should("be.visible");
          });
        });
      });
    });
  });
});
