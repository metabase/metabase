const { H } = cy;

describe("scenarios > embedding > themes > upsell", () => {
  describe("OSS", { tags: "@OSS" }, () => {
    beforeEach(() => {
      H.restore();
      cy.signInAsAdmin();
    });

    it("shows the upsell with Metabase Pro copy and an external upgrade link", () => {
      cy.visit("/embedding/appearance");

      cy.log("nav label has an upsell gem");
      cy.findByRole("navigation", { name: "Embedding hub" })
        .findByRole("link", { name: "Appearance" })
        .findByTestId("upsell-gem")
        .should("exist");

      H.main().within(() => {
        cy.log("upsell copy matches the Figma");
        cy.findByText("Metabase Pro").should("be.visible");
        cy.findByRole("heading", { name: "Create custom themes" }).should(
          "be.visible",
        );
        cy.findByText(
          "Fine-tune the appearance of your embedded content with colors and fonts.",
        ).should("be.visible");

        cy.log("CTA is an external upgrade link for non-hosted instances");
        cy.findByRole("link", { name: "Upgrade to Pro" })
          .should("be.visible")
          .and(($link) => {
            const href = new URL($link.attr("href") ?? "");
            expect(href.pathname).to.eq("/upgrade");
            expect(href.searchParams.get("utm_campaign")).to.eq(
              "embedding-themes",
            );
            expect(href.searchParams.get("source_plan")).to.eq("oss");
          });

        cy.log("theme listing controls are not rendered");
        cy.findByRole("button", { name: /New theme/ }).should("not.exist");
      });
    });
  });

  describe("Starter", { tags: "@EE" }, () => {
    beforeEach(() => {
      H.restore();
      cy.signInAsAdmin();
      H.activateToken("starter");
    });

    it("shows the Upgrade to Pro CTA, or Try for free when a trial is available", () => {
      cy.log("no trial → CTA stays 'Upgrade to Pro'");
      cy.intercept("POST", "/api/ee/cloud-proxy/mb-plan-trial-up-available", {
        body: { available: false, plan_alias: "pro-cloud" },
      }).as("trialUnavailable");

      cy.visit("/embedding/appearance");
      cy.wait("@trialUnavailable");

      cy.log("nav label has an upsell gem");
      cy.findByRole("navigation", { name: "Embedding hub" })
        .findByRole("link", { name: "Appearance" })
        .findByTestId("upsell-gem")
        .should("exist");

      H.main().within(() => {
        cy.findByText("Metabase Pro").should("be.visible");
        cy.findByRole("heading", { name: "Create custom themes" }).should(
          "be.visible",
        );
        cy.findByText(
          "Fine-tune the appearance of your embedded content with colors and fonts.",
        ).should("be.visible");

        cy.log("hosted starter admins can upgrade (opens the upgrade modal)");
        cy.findByRole("button", { name: "Upgrade to Pro" }).should(
          "be.visible",
        );

        cy.log("contact-admin fallback is not rendered for admins");
        cy.findByText(/Please ask a Metabase Store Admin/).should("not.exist");

        cy.log("no trial → no trial line");
        cy.findByText(/14 day trial/).should("not.exist");
      });

      cy.log(
        "trial is available → CTA switches to 'Try for free' and trial line appears",
      );
      cy.intercept("POST", "/api/ee/cloud-proxy/mb-plan-trial-up-available", {
        body: { available: true, plan_alias: "pro-cloud" },
      }).as("trialAvailable");

      cy.reload();
      cy.wait("@trialAvailable");

      H.main().within(() => {
        cy.findByRole("heading", { name: "Create custom themes" }).should(
          "be.visible",
        );

        cy.log("trial line is rendered");
        cy.findByText(
          /Get a 14 day trial of this and other Pro features/,
        ).should("be.visible");

        cy.log("button text switches to 'Try for free'");
        cy.findByRole("button", { name: "Try for free" }).should("be.visible");
        cy.findByRole("button", { name: "Upgrade to Pro" }).should("not.exist");
      });
    });
  });
});
