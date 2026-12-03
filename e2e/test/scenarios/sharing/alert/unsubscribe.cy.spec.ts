const { H } = cy;
import { WEBMAIL_CONFIG } from "e2e/support/cypress_data";
import {
  ADMIN_USER_ID,
  ORDERS_COUNT_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import type {
  Notification,
  UndoUnsubscribeRequest,
  UndoUnsubscribeResponse,
  UnsubscribeRequest,
  UnsubscribeResponse,
} from "metabase-types/api";

describe("scenarios > alert unsubscribe", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  describe("email unsubscribe", { tags: "@external" }, () => {
    beforeEach(() => {
      H.setupSMTP();
    });

    it("lets an external recipient unsubscribe and Undo from a saved alert email", () => {
      const email = "non-user@example.com";

      H.createQuestionAlert({
        card_id: ORDERS_COUNT_QUESTION_ID,
        send_once: false,
        send_condition: "has_result",
        user_id: ADMIN_USER_ID,
        cron_schedule: "0 0 9 * * ?",
        handlers: [
          {
            channel_type: "channel/email",
            recipients: [
              {
                type: "notification-recipient/raw-value",
                details: { value: email },
              },
            ],
          },
        ],
      }).then(({ body: notification }: Cypress.Response<Notification>) => {
        cy.request("POST", `/api/notification/${notification.id}/send`);
        cy.signOut();

        H.getInbox().then(
          ({
            body: emails,
          }: Cypress.Response<{ id: string; subject: string }[]>) => {
            const message = emails.find(
              ({ subject }) => subject === "Alert: Orders, Count has results",
            );
            if (!message) {
              throw new Error("Expected the saved alert email");
            }
            cy.visit(
              `http://localhost:${WEBMAIL_CONFIG.WEB_PORT}/email/${message.id}/html`,
            );
          },
        );

        cy.intercept("POST", "/api/notification/unsubscribe").as("unsubscribe");
        cy.intercept("POST", "/api/notification/unsubscribe/undo").as("undo");

        cy.findAllByRole("link", { name: "Orders, Count" }).should(
          "be.visible",
        );
        cy.findByRole("link", { name: "Unsubscribe" }).click();
        cy.findByRole("button", { name: "Confirm unsubscribe" }).should(
          "be.visible",
        );
        cy.getCookie("metabase.SESSION").should("be.null");
        cy.get("@unsubscribe.all").should("have.length", 0);

        cy.findByRole("button", { name: "Confirm unsubscribe" }).click();
        cy.wait<UnsubscribeRequest, UnsubscribeResponse>("@unsubscribe").then(
          ({ response }) => {
            expect(response?.statusCode).to.equal(200);
            const token = response?.body.undo_token;
            expect(token).to.be.a("string").and.not.be.empty;

            cy.findByRole("button", { name: "Undo" }).should("be.visible");
            cy.task<Notification>("requestAsAdmin", {
              url: `/api/notification/${notification.id}`,
            })
              .its("handlers.0.recipients")
              .should("be.empty");

            cy.findByRole("button", { name: "Undo" }).click();
            cy.wait<UndoUnsubscribeRequest, UndoUnsubscribeResponse>(
              "@undo",
            ).then(({ request, response }) => {
              expect(request.body).to.deep.equal({ undo_token: token });
              expect(response?.statusCode).to.equal(200);
            });
          },
        );

        cy.findByRole("button", { name: "Unsubscribe" }).should("be.visible");
        cy.task<Notification>("requestAsAdmin", {
          url: `/api/notification/${notification.id}`,
        })
          .its("handlers.0.recipients")
          .should("have.length", 1)
          .its("0.details.value")
          .should("equal", email);
        cy.getCookie("metabase.SESSION").should("be.null");

        cy.findByRole("button", { name: "Unsubscribe" }).click();
        cy.wait<UnsubscribeRequest, UnsubscribeResponse>("@unsubscribe")
          .its("response.statusCode")
          .should("equal", 200);
        cy.findByRole("button", { name: "Undo" }).should("be.visible");
        cy.task<Notification>("requestAsAdmin", {
          url: `/api/notification/${notification.id}`,
        })
          .its("handlers.0.recipients")
          .should("be.empty");
      });
    });
  });
});
