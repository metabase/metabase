const { H } = cy;
import { METABASE_SECRET_KEY } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  ORDERS_DASHBOARD_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";

const standalonePath = "/embedding/security";

// These tests run only on OSS builds, without a token.
describe("scenarios > embedding > smoke tests", { tags: "@OSS" }, () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.updateSetting("show-modular-embed-terms", false);
  });

  it("should not offer to share or embed models (metabase#20815)", () => {
    cy.intercept("POST", "/api/dataset").as("dataset");

    cy.request("PUT", `/api/card/${ORDERS_QUESTION_ID}`, { type: "model" });

    cy.visit(`/model/${ORDERS_QUESTION_ID}`);
    cy.wait("@dataset");

    cy.findByTestId("view-footer").within(() => {
      cy.icon("download").should("exist");
    });

    H.sharingMenuButton().should("not.exist");
  });

  context("embedding disabled", () => {
    beforeEach(() => {
      // We enable embedding by default in the default snapshot that all tests are using.
      // That's why we need to disable it here.
      resetEmbedding();
    });

    it("should not let you use non-guest auth methods", () => {
      H.visitQuestion(ORDERS_QUESTION_ID);

      H.openEmbedJsModal();
      H.embedModalEnableEmbedding();

      H.embedModalContent().within(() => {
        cy.findByLabelText("Guest").should("be.checked");
        cy.findByLabelText("Metabase account (SSO)").should("be.disabled");
      });
    });
  });

  context("embedding enabled", () => {
    const ids = {
      question: ORDERS_QUESTION_ID,
      dashboard: ORDERS_DASHBOARD_ID,
    };
    ["question", "dashboard"].forEach((object) => {
      it(`should be able to publish/embed and then unpublish a ${object} without filters`, () => {
        cy.request("PUT", "/api/setting/enable-embedding-modular", {
          value: true,
        });
        const embeddableObject = object === "question" ? "card" : "dashboard";
        const objectName =
          object === "question" ? "Orders" : "Orders in a dashboard";

        cy.intercept("PUT", `/api/${embeddableObject}/${ids[object]}`).as(
          "embedObject",
        );
        cy.intercept("GET", `/api/${embeddableObject}/embeddable`).as(
          "currentlyEmbeddedObject",
        );

        if (object === "dashboard") {
          H.createQuestion({
            name: "Total Orders",
            dashboard_id: ORDERS_DASHBOARD_ID,
            database_id: SAMPLE_DATABASE.id,
            query: {
              "source-table": SAMPLE_DATABASE.ORDERS_ID,
              aggregation: [["count"]],
            },
            display: "scalar",
          });
        }

        visitAndEnableSharing(object);

        H.modal().within(() => {
          cy.findByRole("tab", { name: "Look and Feel" }).click();

          cy.findByText("Theme");
          cy.findByLabelText(
            object === "dashboard" ? "Dashboard title" : "Question title",
          );
          cy.findByLabelText(
            object === "dashboard" ? "Dashboard border" : "Question border",
          );
          cy.findByText(
            (_, element) =>
              element.textContent ===
              "You can change the font with a paid plan.",
          );

          cy.findByText(
            object === "dashboard"
              ? "Results (csv, xlsx, json, png)"
              : "Download (csv, xlsx, json, png)",
          ).should("not.exist");
          if (object === "dashboard") {
            cy.findByLabelText("Export to PDF").should("not.exist");
          }

          cy.findByRole("tab", { name: "Parameters" }).click();

          cy.findByText(
            `This ${object} doesn't have any parameters to configure yet.`,
          );

          cy.findByText(
            `You will need to publish this ${object} before you can embed it in another application.`,
          );

          cy.button("Publish").click();

          cy.wait("@embedObject");
        });

        H.visitIframe();
        cy.url().should("contain", `/embed/${object}/`);

        cy.findByTestId("embed-frame").within(() => {
          cy.findByRole("heading", { name: objectName });
          cy.findAllByRole("gridcell").contains("37.65");

          if (object === "dashboard") {
            cy.findByText("Total Orders");
            cy.findByText("18,760");
          }
        });

        cy.findByRole("contentinfo").within(() => {
          cy.findByRole("link", { name: "Powered by Metabase" })
            .should("have.attr", "href")
            .and("contain", "https://www.metabase.com?");
        });

        cy.log(
          `Make sure the ${object} shows up in the standalone embeds page`,
        );
        cy.signInAsAdmin();
        cy.visit(standalonePath);
        cy.wait("@currentlyEmbeddedObject");

        const sectionTestId = {
          dashboard: "-embedded-dashboards-setting",
          question: "-embedded-questions-setting",
        }[object];

        cy.findByTestId(sectionTestId)
          .find("tbody tr")
          .should("have.length", 1)
          .and("contain", objectName);

        cy.log(`Unpublish ${object}`);
        visitAndEnableSharing(object, false);

        H.modal().within(() => {
          cy.findByText(
            `This ${object} is published and ready to be embedded.`,
          );
          cy.button("Unpublish").click();

          cy.wait("@embedObject");

          cy.findByRole("tab", { name: "Parameters" }).click();
        });

        H.visitIframe();

        cy.findByTestId("embed-frame").findByText(
          "Embedding is not enabled for this object.",
        );

        cy.intercept("GET", "/api/card/embeddable").as("embeddableCards");
        cy.intercept("GET", "/api/dashboard/embeddable").as(
          "embeddableDashboards",
        );
        cy.signInAsAdmin();
        cy.visit(standalonePath);
        cy.wait(["@embeddableCards", "@embeddableDashboards"]).each(
          (interception) => {
            expect(interception.response.body).to.have.length(0);
          },
        );
        cy.findByTestId("embedding-secret-key-setting").should("be.visible");

        // The hub's Security tab renders this section only when published
        // guest embeds exist, so unpublishing empties it rather than
        // leaving a section with no rows.
        mainPage().findByTestId("embedded-resources").should("not.exist");
      });
    });

    it("should replace the masked embedding secret and invalidate the previous embed URL", () => {
      cy.request("PUT", "/api/setting/enable-embedding-modular", {
        value: true,
      });

      cy.request("PUT", `/api/card/${ORDERS_QUESTION_ID}`, {
        enable_embedding: true,
      });
      visitAndEnableSharing("question", false);

      H.modal().within(() => {
        cy.findByRole("tab", { name: "Parameters" }).click();

        cy.findByText("Preview").click();
      });

      H.getEmbeddedPageUrl({
        resource: { question: ORDERS_QUESTION_ID },
        params: {},
      }).then(({ url, qs, onBeforeLoad }) => {
        cy.signOut();
        cy.visit(url, { qs, onBeforeLoad });

        cy.findByTestId("embed-frame").contains("37.65");

        cy.signInAsAdmin();
        cy.visit(standalonePath);

        cy.findByTestId("embedding-secret-key-setting")
          .findByRole("textbox")
          .should("have.value", `**********${METABASE_SECRET_KEY.slice(-2)}`)
          .and("have.attr", "readonly");
        cy.button("Regenerate key").click();
        H.modal().findByRole("button", { name: "Yes", exact: true }).click();
        cy.intercept("PUT", "/api/setting/embedding-secret-key").as(
          "replaceSecret",
        );
        H.modal()
          .findByLabelText("New secret key")
          .should(($input) => {
            expect($input.val()).to.match(/^[a-f0-9]{64}$/);
          })
          .invoke("val")
          .then((secretKey) => {
            H.modal()
              .findByRole("button", { name: "Done", exact: true })
              .click();
            cy.wait("@replaceSecret");
            cy.findByTestId("embedding-secret-key-setting")
              .findByRole("textbox")
              .should("have.value", `**********${secretKey.slice(-2)}`);
          });

        cy.log("Visit the embedding url generated with the old token");
        cy.visit(url, { qs, onBeforeLoad });
        cy.findByTestId("embed-frame").findByText(
          "Message seems corrupt or manipulated",
        );
      });
    });
  });
});

function resetEmbedding() {
  H.updateSetting("enable-embedding-modular", false);
  H.updateSetting("embedding-secret-key", null);
}

function visitAndEnableSharing(object, unpublishBeforeOpen = true) {
  const { id, visitFunction } = {
    question: {
      id: ORDERS_QUESTION_ID,
      visitFunction: H.visitQuestion,
    },
    dashboard: {
      id: ORDERS_DASHBOARD_ID,
      visitFunction: H.visitDashboard,
    },
  }[object];

  visitFunction(id);

  H.openLegacyStaticEmbeddingModal({
    resource: object,
    resourceId: id,
    unpublishBeforeOpen,
  });
}

function mainPage() {
  return cy.findByTestId("embedding-hub-main");
}
