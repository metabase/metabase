const { H } = cy;

describe("scenarios > visualizations > funnel chart > filters", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should not alter visualization type when applying filter on a native question (metabase#17524-1)", () => {
    H.createNativeQuestion(
      {
        native: {
          query:
            "select * from (\nselect 'A' step, 41 users, 42 median union all\nselect 'B' step, 31 users, 32 median union all\nselect 'C' step, 21 users, 22 median union all\nselect 'D' step, 11 users, 12 median\n) x\n[[where users>{{num}}]]\n",
          "template-tags": {
            num: {
              id: "d7f1fb15-c7b8-6051-443d-604b6ed5457b",
              name: "num",
              "display-name": "Num",
              type: "number",
              default: null,
            },
          },
        },
        display: "funnel",
        visualization_settings: {
          "funnel.dimension": "STEP",
          "funnel.metric": "USERS",
        },
      },
      { visitQuestion: true },
    );

    cy.intercept("POST", "/api/card/*/query").as("cardQuery");

    H.filterWidget().type("20");

    // eslint-disable-next-line metabase/no-unsafe-element-filtering
    cy.icon("play").last().click();
    cy.wait("@cardQuery");

    cy.findAllByTestId("funnel-chart-header").should("have.length", 3);
    H.queryBuilderHeader().button("Save").should("not.exist");
  });
});
