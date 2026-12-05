const { H } = cy;

import { SAMPLE_DB_ID, SAMPLE_DB_SCHEMA_ID } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  ADMIN_PERSONAL_COLLECTION_ID,
  ORDERS_DASHBOARD_DASHCARD_ID,
  ORDERS_DASHBOARD_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import type {
  DashboardDetails,
  NativeQuestionDetails,
  StructuredQuestionDetails,
} from "e2e/support/helpers";
import type {
  CardId,
  DashboardId,
  DashboardParameterMapping,
  Field,
  FieldId,
  GetFieldValuesResponse,
  Parameter,
  RowValue,
} from "metabase-types/api";
import { createMockDashboardCard } from "metabase-types/api/mocks";

const {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  REVIEWS,
  REVIEWS_ID,
  PEOPLE,
  PEOPLE_ID,
} = SAMPLE_DATABASE;

describe("issues 8030 and 32444", () => {
  const question1Details = {
    name: "Q1",
    query: { "source-table": PRODUCTS_ID, limit: 2 },
  };

  const questionWithFilter = {
    name: "Question with Filter",
    type: "query",
    query: {
      "source-table": ORDERS_ID,
      limit: 2,
      filter: [">", ["field", ORDERS.TOTAL, null], 100],
    },
  };

  const unconnectedQuestion = {
    name: "Unconnected",
    query: { "source-table": PEOPLE_ID, limit: 2 },
  };

  const addFilterValue = (value: string) => {
    H.filterWidget().click();
    cy.findByText(value).click();
    cy.button("Add filter").click();
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should not reload dashboard cards not connected to a filter (metabase#8030, metabase#32444)", () => {
    H.createDashboardWithQuestions({
      questions: [question1Details, questionWithFilter, unconnectedQuestion],
      cards: [
        { row: 0, col: 0, size_x: 8, size_y: 6 },
        { row: 0, col: 8, size_x: 8, size_y: 6 },
        { row: 0, col: 16, size_x: 8, size_y: 6 },
      ],
    }).then(({ dashboard }) => {
      cy.intercept(
        "POST",
        `/api/dashboard/${dashboard.id}/dashcard/*/card/*/query`,
      ).as("getCardQuery");

      H.visitDashboard(dashboard.id);
      H.editDashboard();

      cy.get("@getCardQuery.all").should("have.length", 3);

      H.setFilter("Text or Category", "Is");
      H.selectDashboardFilter(cy.findAllByTestId("dashcard").first(), "Title");

      H.undoToast().findByRole("button", { name: "Auto-connect" }).click();

      cy.findAllByTestId("dashcard")
        .eq(1)
        .findByLabelText("Disconnect")
        .click();

      H.saveDashboard();

      // Saving exits edit mode and reloads the dashcards in view mode. How
      // many post-save card queries fire is not deterministic (cached results
      // may be reused), so rather than counting them we wait for the reload to
      // start and then for all cards to settle before re-aliasing below.
      // Otherwise a still in-flight post-save query would be captured by the
      // new intercept on the same URL and miscounted as a filter-triggered
      // query.
      cy.wait("@getCardQuery");
      H.waitForDashcardsToLoad({ count: 3 });

      // Reset the intercept after save so we only count filter-triggered queries.
      cy.intercept(
        "POST",
        `/api/dashboard/${dashboard.id}/dashcard/*/card/*/query`,
      ).as("getCardQueryAfterFilter");

      addFilterValue("Aerodynamic Bronze Hat");

      cy.wait("@getCardQueryAfterFilter");
      // Only the card connected to the filter should re-execute.
      cy.get("@getCardQueryAfterFilter.all").should("have.length", 1);
    });
  });
});

describe("issue 12720, issue 47172", () => {
  function clickThrough(
    title: string,
    { beforeClick }: { beforeClick?: () => void } = {},
  ) {
    H.visitDashboard(ORDERS_DASHBOARD_ID);
    beforeClick?.();
    cy.findAllByTestId("dashcard-container").contains(title).click();

    cy.location("pathname").should("match", /^\/question/);
    cy.location("search").should("contain", dashboardFilter.default);
    H.filterWidget().contains("After January 1, 2029");
    cy.findByTestId("question-row-count").should(
      "have.text",
      "Showing 1,980 rows",
    );
  }
  // After January 1st, 2029
  const dashboardFilter = {
    default: "2029-01-01~",
    id: "d3b78b27",
    name: "Date Filter",
    slug: "date_filter",
    type: "date/all-options",
  };

  const questionDetails = {
    name: "12720_SQL",
    native: {
      query: "SELECT * FROM ORDERS WHERE {{filter}}",
      "template-tags": {
        filter: {
          id: "1d006bb7-045f-6c57-e41b-2661a7648276",
          name: "filter",
          "display-name": "Filter",
          type: "dimension",
          "field-id": ORDERS.CREATED_AT,
          "widget-type": "date/all-options",
          default: null,
        },
      },
    },
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    // In this test we're using already present question ("Orders") and the dashboard with that question ("Orders in a dashboard")
    cy.request("PUT", `/api/dashboard/${ORDERS_DASHBOARD_ID}`, {
      parameters: [dashboardFilter],
    });

    H.createNativeQuestion(questionDetails).then(({ body: { id: SQL_ID } }) => {
      H.updateDashboardCards({
        dashboard_id: ORDERS_DASHBOARD_ID,
        cards: [
          {
            card_id: SQL_ID,
            row: 0,
            col: 8, // making sure it doesn't overlap the existing card
            size_x: 7,
            size_y: 5,
            parameter_mappings: [
              {
                parameter_id: dashboardFilter.id,
                card_id: SQL_ID,
                target: ["dimension", ["template-tag", "filter"]],
              },
            ],
          },
          // add filter to existing card
          {
            id: ORDERS_DASHBOARD_DASHCARD_ID,
            card_id: ORDERS_QUESTION_ID,
            row: 0,
            col: 0,
            size_x: 7,
            size_y: 5,
            parameter_mappings: [
              {
                parameter_id: dashboardFilter.id,
                card_id: ORDERS_QUESTION_ID,
                target: ["dimension", ["field", ORDERS.CREATED_AT, null]],
              },
            ],
          },
        ],
      });
    });
  });

  it("should show QB question on a dashboard with filter connected to card without data-permission (metabase#12720)", () => {
    cy.signIn("readonly");

    cy.intercept("POST", "/api/card/*/query").as("cardQuery");

    clickThrough("12720_SQL", {
      beforeClick: () => {
        cy.log(
          "Run a native field filter with an open date range (metabase#47172)",
        );
        H.getDashboardCard(1).within(() => {
          cy.findByTestId("table-root").should("be.visible");
          cy.findByText("There was a problem displaying this chart.").should(
            "not.exist",
          );
        });
      },
    });
    cy.wait("@cardQuery");
    cy.location("search").should("eq", `?filter=${dashboardFilter.default}`);
    H.tableInteractive().should("be.visible").and("contain", "97.44");

    clickThrough("Orders");
  });
});

describe("issue 12985 > dashboard filter dropdown/search", () => {
  const categoryFilter = {
    name: "Category",
    slug: "category",
    id: "2a12e66c",
    type: "string/=",
    sectionId: "string",
  };

  const dashboardDetails = { parameters: [categoryFilter] };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should work for saved nested questions (metabase#12985-1)", () => {
    H.createQuestion({
      name: "Q1",
      query: { "source-table": PRODUCTS_ID },
    }).then(({ body: { id: Q1_ID } }) => {
      // Create nested card based on the first one
      const nestedQuestion = {
        name: "Q2",
        query: { "source-table": `card__${Q1_ID}` },
      };

      H.createQuestionAndDashboard({
        questionDetails: nestedQuestion,
        dashboardDetails,
      }).then(({ body: { id, card_id, dashboard_id } }) => {
        cy.log("Connect dashboard filters to the nested card");

        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 13,
              size_y: 8,
              series: [],
              visualization_settings: {},
              // Connect filter to the card
              parameter_mappings: [
                {
                  parameter_id: categoryFilter.id,
                  card_id,
                  target: ["dimension", ["field", PRODUCTS.CATEGORY, null]],
                },
              ],
            },
          ],
        });

        H.visitDashboard(dashboard_id);
      });
    });

    H.filterWidget().contains("Category").click();
    cy.log("Failing to show dropdown in v0.36.0 through v.0.37.0");

    H.popover().within(() => {
      cy.findByText("Doohickey");
      cy.findByText("Gizmo");
      cy.findByText("Widget");
      cy.findByText("Gadget").click();
    });
    cy.button("Add filter").click();

    cy.location("search").should("eq", "?category=Gadget");
    H.getDashboardCard().within(() => H.assertTableRowsCount(53));
  });
});

describe("issues 15119 and 16112", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    cy.request("PUT", `/api/field/${REVIEWS.REVIEWER}`, {
      has_field_values: "list",
      semantic_type: "type/Category",
    });

    cy.request("PUT", `/api/field/${REVIEWS.RATING}`, {
      has_field_values: "list",
      semantic_type: "type/Category",
    });
  });

  it("user without data permissions should be able to use dashboard filters (metabase#15119, metabase#16112)", () => {
    const questionDetails = {
      name: "15119",
      query: { "source-table": REVIEWS_ID },
    };

    const ratingFilter = {
      name: "Rating Filter",
      slug: "rating",
      id: "5dfco74e",
      type: "string/=",
      sectionId: "string",
    };

    const reviewerFilter = {
      name: "Reviewer Filter",
      slug: "reviewer",
      id: "ad1c877e",
      type: "string/=",
      sectionId: "string",
    };

    const dashboardDetails = { parameters: [reviewerFilter, ratingFilter] };

    H.createQuestionAndDashboard({ questionDetails, dashboardDetails }).then(
      ({ body: { id, card_id, dashboard_id } }) => {
        // Connect filters to the card
        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 16,
              size_y: 9,
              visualization_settings: {},
              parameter_mappings: [
                {
                  parameter_id: ratingFilter.id,
                  card_id,
                  target: ["dimension", ["field", REVIEWS.RATING, null]],
                },
                {
                  parameter_id: reviewerFilter.id,
                  card_id,
                  target: ["dimension", ["field", REVIEWS.REVIEWER, null]],
                },
              ],
            },
          ],
        });

        // Actually need to setup the linked filter:
        H.visitDashboard(dashboard_id);
        H.editDashboard();
        cy.findByText("Rating Filter").click();
        cy.findByText("Linked filters").click();

        H.sidebar().findByRole("switch").click({ force: true });
        H.sidebar().findByRole("switch").should("be.checked");

        H.saveDashboard();

        cy.signIn("nodata");
        H.visitDashboard(dashboard_id);
      },
    );

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText(reviewerFilter.name).click();
    H.popover().contains("adam").click();
    cy.button("Add filter").click();

    H.getDashboardCard().within(() => {
      H.assertTableRowsCount(1);
      cy.findAllByTestId("cell-data").should("contain", "adam");
    });
    cy.location("search").should("eq", "?rating=&reviewer=adam");

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText(ratingFilter.name).click();

    H.popover().contains("5").click();
    cy.button("Add filter").click();

    H.getDashboardCard().within(() => {
      H.assertTableRowsCount(1);
      cy.findAllByTestId("cell-data")
        .should("contain", "adam")
        .and("contain", "5");
    });
    cy.location("search").should("eq", "?rating=5&reviewer=adam");
  });
});

describe("issue 16177", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    cy.request("PUT", `/api/field/${ORDERS.QUANTITY}`, {
      coercion_strategy: "Coercion/UNIXSeconds->DateTime",
      semantic_type: null,
    });
  });

  it("should not lose the default value of the parameter connected to a field with a coercion strategy applied (metabase#16177)", () => {
    H.visitDashboard(ORDERS_DASHBOARD_ID);
    H.editDashboard();
    H.setFilter("Date picker", "All Options");
    H.selectDashboardFilter(H.getDashboardCard(), "Quantity");
    H.dashboardParameterSidebar().findByText("No default").click();
    H.popover().findByText("Yesterday").click();
    H.saveDashboard();
    H.filterWidget().findByText("Yesterday").should("be.visible");
    H.visitDashboard(ORDERS_DASHBOARD_ID);
    H.filterWidget().findByText("Yesterday").should("be.visible");
  });
});

describe("issue 20656", () => {
  const filter = {
    name: "ID",
    slug: "id",
    id: "11d79abe",
    type: "id",
    sectionId: "id",
  };

  const questionDetails = {
    query: { "source-table": PRODUCTS_ID, limit: 2 },
    // Admin's personal collection is always the first one (hence, the id 1)
    collection_id: ADMIN_PERSONAL_COLLECTION_ID,
  };

  const dashboardDetails = {
    parameters: [filter],
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should allow a user to visit a dashboard even without a permission to see the dashboard card (metabase#20656, metabase#24536)", () => {
    H.createQuestionAndDashboard({ questionDetails, dashboardDetails }).then(
      ({ body: { id, card_id, dashboard_id } }) => {
        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 24,
              size_y: 10,
              parameter_mappings: [
                {
                  parameter_id: filter.id,
                  card_id,
                  target: ["dimension", ["field", PRODUCTS.ID, null]],
                },
              ],
            },
          ],
        });

        cy.signInAsNormalUser();

        H.visitDashboard(dashboard_id);
      },
    );

    // Make sure the filter widget is there
    H.filterWidget();
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Sorry, you don't have permission to see this card.");

    // Trying to edit the filter should not show mapping fields and shouldn't break frontend (metabase#24536)
    H.editDashboard();

    H.filterWidget({ isEditing: true }).click();

    H.getDashboardCard().within(() => {
      cy.findByText("Column to filter on");
      cy.icon("key");
    });
  });
});

describe("issue 21528", () => {
  const NATIVE_QUESTION_DETAILS: NativeQuestionDetails = {
    name: "Orders with Product ID filter",
    native: {
      query: "select * from ORDERS where {{product_id}}",
      "template-tags": {
        product_id: {
          type: "dimension",
          name: "product_id",
          id: "56708d23-6f01-42b7-98ed-f930295d31b9",
          "display-name": "Product ID",
          "field-id": ORDERS.PRODUCT_ID,
          "widget-type": "id",
        },
      },
    },
    parameters: [
      {
        id: "56708d23-6f01-42b7-98ed-f930295d31b9",
        type: "id",
        target: ["dimension", ["template-tag", "product_id"]],
        name: "Product ID",
        slug: "product_id",
      },
    ],
  };

  const DASHBOARD_DETAILS = {
    name: "Dashboard with ID filter",
    parameters: [
      {
        id: "9f85cd3d",
        name: "Product ID",
        sectionId: "id",
        slug: "product_id",
        type: "id",
      },
    ],
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    H.createNativeQuestion(NATIVE_QUESTION_DETAILS, {
      wrapId: true,
      idAlias: "questionId",
    });

    cy.log(
      "set Orders.Product_ID `Filtering on this field`: `A list of all values`",
    );
    cy.request("PUT", `/api/field/${ORDERS.PRODUCT_ID}`, {
      has_field_values: "list",
    });

    cy.log("set Orders.Product_ID `Display values`: `Use foreign key > Title`");
    cy.request("POST", `/api/field/${ORDERS.PRODUCT_ID}/dimension`, {
      type: "external",
      name: "Product ID",
      human_readable_field_id: PRODUCTS.TITLE,
    });

    H.createDashboard(DASHBOARD_DETAILS).then(
      ({ body: { id: dashboardId } }) => {
        cy.wrap(dashboardId).as("dashboardId");
      },
    );

    cy.then(function () {
      H.addOrUpdateDashboardCard({
        card_id: this.questionId,
        dashboard_id: this.dashboardId,
        card: {
          parameter_mappings: [
            {
              card_id: this.questionId,
              parameter_id: "9f85cd3d",
              target: ["dimension", ["template-tag", "product_id"]],
            },
          ],
        },
      });
    });
  });

  it("should show dashboard ID filter values when mapped to a native question with a foreign key field filter", () => {
    cy.get<CardId>("@questionId").then((questionId) => {
      cy.visit(`/question/${questionId}`);
    });

    cy.findByTestId("native-query-top-bar").findByText("Product ID").click();
    H.popover().contains("Rustic Paper Wallet - 1").should("be.visible");

    // Navigating to another page via JavaScript is faster than using `cy.visit("/dashboard/:dashboard-id")` to load the whole page again.
    H.openNavigationSidebar();
    H.navigationSidebar().findByText("Our analytics").click();
    cy.findByRole("main").findByText(DASHBOARD_DETAILS.name).click();

    H.dashboardParametersContainer().findByText("Product ID").click();
    H.popover().contains("Aerodynamic Bronze Hat - 144").should("be.visible");

    cy.log("The following scenario breaks on 46");
    // Navigating to another page via JavaScript is faster than using `cy.visit("/admin/datamodel")` to load the whole page again.
    H.goToAdmin();
    H.appBar().findByText("Table Metadata").click();
    cy.findByRole("main")
      .findByText("Start by selecting data to model")
      .should("be.visible");
    cy.location("pathname").should(
      "eq",
      `/admin/datamodel/database/${SAMPLE_DB_ID}/schema/${SAMPLE_DB_SCHEMA_ID}`,
    );
    H.goToMainApp();

    H.openNavigationSidebar();
    H.navigationSidebar().findByText("Our analytics").click();
    cy.findByRole("main").findByText(DASHBOARD_DETAILS.name).click();

    // Assert that the dashboard ID filter values is still showing correctly again.
    H.dashboardParametersContainer().findByText("Product ID").click();
    H.popover().contains("Aerodynamic Bronze Hat - 144").should("be.visible");
  });
});

describe("issue 22788", () => {
  const ccName = "Custom Category";
  const ccDisplayName = "Products.Custom Category";

  const questionDetails = {
    name: "22788",
    query: {
      "source-table": PRODUCTS_ID,
      expressions: { [ccName]: ["field", PRODUCTS.CATEGORY, null] },
      limit: 5,
    },
  };

  const filter = {
    name: "Text",
    slug: "text",
    id: "a7565817",
    type: "string/=",
    sectionId: "string",
  };

  const dashboardDetails = {
    name: "22788D",
    parameters: [filter],
  };

  function assertFilteredByGizmo() {
    H.getDashboardCard().within(() => {
      cy.findByText("Mediocre Wooden Table").should("be.visible");
      cy.findByText("Doohickey").should("not.exist");
    });
  }

  function addFilterAndAssert() {
    H.getDashboardCard().findAllByText("Doohickey").should("not.be.empty");

    H.filterWidget().click();
    H.dashboardParametersPopover().within(() => {
      H.fieldValuesCombobox().type("Gizmo");
      cy.button("Add filter").click();
    });

    assertFilteredByGizmo();
  }

  function openFilterSettings() {
    H.filterWidget({ isEditing: true }).click();
  }

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    H.createQuestionAndDashboard({ questionDetails, dashboardDetails }).then(
      ({ body: { dashboard_id, card_id, id } }) => {
        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 11,
              size_y: 6,
              parameter_mappings: [
                {
                  parameter_id: filter.id,
                  card_id,
                  target: ["dimension", ["expression", ccName, null]],
                },
              ],
            },
          ],
        });

        H.visitDashboard(dashboard_id);
      },
    );
  });

  it("should not drop filter connected to a custom column on a second dashboard edit (metabase#22788)", () => {
    addFilterAndAssert();

    H.editDashboard();

    openFilterSettings();

    // Make sure the filter is still connected to the custom column

    H.getDashboardCard().within(() => {
      cy.findByText("Column to filter on");
      cy.findByText(ccDisplayName);
    });

    // need to actually change the dashboard to test a real save
    H.sidebar().within(() => {
      cy.findByDisplayValue("Text").clear().type("my filter text");
      cy.button("Done").click();
    });

    H.saveDashboard();

    cy.location("search").should("eq", "?my_filter_text=Gizmo");
    cy.reload();
    assertFilteredByGizmo();
  });
});

describe("issue 25374", () => {
  const questionName = "25374";
  const questionDetails: NativeQuestionDetails = {
    name: questionName,
    native: {
      "template-tags": {
        num: {
          id: "f7672b4d-1e84-1fa8-bf02-b5e584cd4535",
          name: "num",
          "display-name": "Num",
          type: "number",
          default: null,
        },
      },
      query: "select count(*) from orders where id in ({{num}})",
    },
    parameters: [
      {
        id: "f7672b4d-1e84-1fa8-bf02-b5e584cd4535",
        type: "number/=",
        target: ["variable", ["template-tag", "num"]],
        name: "Num",
        slug: "num",
        default: null,
      },
    ],
  };

  const filterDetails = {
    name: "Equal to",
    slug: "equal_to",
    id: "10c0d4ba",
    type: "number/=",
    sectionId: "number",
  };

  const dashboardDetails = {
    name: "25374D",
    parameters: [filterDetails],
  };

  beforeEach(() => {
    cy.intercept("POST", "/api/card/*/query").as("cardQuery");
    cy.intercept("POST", "/api/dashboard/*/dashcard/*/card/*/query").as(
      "dashcardQuery",
    );

    H.restore();
    cy.signInAsAdmin();

    H.createNativeQuestionAndDashboard({
      questionDetails,
      dashboardDetails,
    }).then(({ body: { id, card_id, dashboard_id } }) => {
      // Connect filter to the card
      cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
        dashcards: [
          {
            id,
            card_id,
            row: 0,
            col: 0,
            size_x: 11,
            size_y: 6,
            parameter_mappings: [
              {
                parameter_id: filterDetails.id,
                card_id,
                target: ["variable", ["template-tag", "num"]],
              },
            ],
          },
        ],
      });

      H.visitDashboard(dashboard_id);
      cy.wait("@dashcardQuery");
      cy.location("search").should("eq", "?equal_to=");

      H.filterWidget().type("1,2,3{enter}");
      cy.wait("@dashcardQuery");

      cy.get(".CardVisualization")
        .should("contain", "COUNT(*)")
        .and("contain", "3");
      cy.findByDisplayValue("1,2,3").should("be.visible");

      cy.location("search").should("eq", "?equal_to=1%2C2%2C3");
    });
  });

  it("should pass comma-separated values down to the question and retain them on refresh and when reverting to default (metabase#25374-1, metabase#25374-2, metabase#25374-3, metabase#25374-4)", () => {
    cy.log("Drill-through and go to the question (metabase#25374-1)");
    H.getDashboardCard(0).findByText(questionName).click();
    cy.wait("@cardQuery");

    H.tableInteractiveHeader().should("contain", "COUNT(*)");
    H.tableInteractiveBody().findByText("3");

    cy.location("search").should("eq", "?num=1%2C2%2C3");

    H.queryBuilderHeader()
      .findByLabelText(`Back to ${dashboardDetails.name}`)
      .click();
    cy.location("search").should("eq", "?equal_to=1%2C2%2C3");
    cy.findByDisplayValue("1,2,3").should("be.visible");

    cy.reload();

    // Make sure filter widget still has all the values
    cy.findByDisplayValue("1,2,3");

    // Make sure the result in the card is correct
    cy.get(".CardVisualization")
      .should("contain", "COUNT(*)")
      .and("contain", "3");

    // Make sure URL search params are correct
    cy.location("search").should("eq", "?equal_to=1%2C2%2C3");

    H.editDashboard();
    cy.findByTestId("edit-dashboard-parameters-widget-container")
      .findByText("Equal to")
      .click();
    H.dashboardParameterSidebar()
      .findByLabelText("Default value")
      .type("1,2,3");

    H.saveDashboard();
    cy.location("search").should("eq", "?equal_to=1%2C2%2C3");
    H.getDashboardCard()
      .findByTestId("table-body")
      .findByTestId("cell-data")
      .should("have.text", "3");

    cy.log("Reset the filter to its default with the widget button");
    cy.button("Clear").click();
    cy.wait("@dashcardQuery");
    H.getDashboardCard().should(
      "contain.text",
      "There was a problem displaying this chart.",
    );
    cy.location("search").should("eq", "?equal_to=");

    cy.button("Reset filter to default state").click();
    cy.wait("@dashcardQuery");
    H.getDashboardCard()
      .findByTestId("table-body")
      .findByTestId("cell-data")
      .should("have.text", "3");
    cy.location("search").should("eq", "?equal_to=1%2C2%2C3");

    cy.log("Reset the filter to its default with 'Reset all filters'");
    cy.button("Clear").click();
    cy.wait("@dashcardQuery");
    cy.location("search").should("eq", "?equal_to=");
    H.getDashboardCard().should(
      "contain.text",
      "There was a problem displaying this chart.",
    );

    cy.findByLabelText("Move, trash, and more…").click();
    H.popover().findByText("Reset all filters").should("be.visible").click();
    cy.wait("@dashcardQuery");
    cy.location("search").should("eq", "?equal_to=1%2C2%2C3");
    H.getDashboardCard()
      .findByTestId("table-body")
      .findByTestId("cell-data")
      .should("have.text", "3");

    // Drill-through and go to the question
    H.getDashboardCard(0).findByText(questionName).click();
    cy.wait("@cardQuery");

    H.tableHeaderColumn("COUNT(*)");
    H.tableInteractiveBody().findByTestId("cell-data").should("have.text", "3");

    cy.location("search").should("eq", "?num=1%2C2%2C3");
  });
});

describe("issue 25908", () => {
  const questionDetails = {
    name: "25908",
    query: {
      "source-table": PRODUCTS_ID,
    },
  };

  const dashboardFilter = {
    name: "Text contains",
    slug: "text_contains",
    id: "28c6ada9",
    type: "string/contains",
    sectionId: "string",
  };

  const dashboardDetails = {
    parameters: [dashboardFilter],
  };

  const CASE_INSENSITIVE_ROWS = 30;

  beforeEach(() => {
    cy.intercept("POST", "/api/dataset").as("dataset");

    H.restore();
    cy.signInAsAdmin();

    H.createQuestionAndDashboard({ questionDetails, dashboardDetails }).then(
      ({ body: { id, card_id, dashboard_id } }) => {
        cy.intercept(
          "POST",
          `/api/dashboard/${dashboard_id}/dashcard/${id}/card/${card_id}/query`,
        ).as("dashcardQuery");

        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 17,
              size_y: 30,
              series: [],
              visualization_settings: {},
              parameter_mappings: [
                {
                  parameter_id: dashboardFilter.id,
                  card_id,
                  target: ["dimension", ["field", PRODUCTS.TITLE, null]],
                },
              ],
            },
          ],
        });

        // Note the capital first letter
        cy.visit(`/dashboard/${dashboard_id}?text_contains=Li`);
        cy.wait("@dashcardQuery");
        H.tableInteractiveBody()
          .findAllByRole("row")
          .should("have.length", CASE_INSENSITIVE_ROWS);
      },
    );
  });

  it("`contains` dashboard filter should respect case insensitivity on a title-drill-through (metabase#25908)", () => {
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText(questionDetails.name).click();
    cy.wait("@dataset");

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Title contains Li");
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText(`Showing ${CASE_INSENSITIVE_ROWS} rows`);
  });
});

describe("issue 26230, issue 27356", () => {
  const FILTER = {
    id: "12345678",
    name: "Text",
    slug: "text",
    type: "string/=",
    sectionId: "string",
  };

  const PARAM_DASHBOARD = "dashboard with a tall card";
  const PARAM_DASHBOARD_2 = "another dashboard with a tall card";
  const REGULAR_DASHBOARD = "dashboard without params";

  function prepareAndVisitDashboards() {
    // A bookmarked dashboard *without* any parameters — this is the switch
    // target that preserves the parameterized -> non-parameterized check
    // (metabase#27356).
    H.createDashboard({ name: REGULAR_DASHBOARD }).then(({ body: { id } }) => {
      bookmarkDashboard(id);
    });

    // A second parameterized dashboard to switch to while the first one's
    // param widget is sticky (metabase#26230).
    H.createDashboard({
      name: PARAM_DASHBOARD_2,
      parameters: [FILTER],
    }).then(({ body: { id } }) => {
      createDashCard(id, FILTER);
      bookmarkDashboard(id);
    });

    // A bookmarked dashboard *with* a parameter and a tall mapped card. We
    // start here so the param widget can become sticky once scrolled
    // (metabase#26230).
    H.createDashboard({
      name: PARAM_DASHBOARD,
      parameters: [FILTER],
    }).then(({ body: { id } }) => {
      createDashCard(id, FILTER);
      bookmarkDashboard(id);
      H.visitDashboard(id);
    });
  }

  function bookmarkDashboard(dashboardId: DashboardId) {
    cy.request("POST", `/api/bookmark/dashboard/${dashboardId}`);
  }

  function createDashCard(dashboardId: DashboardId, mappedFilter: Parameter) {
    cy.request("PUT", `/api/dashboard/${dashboardId}`, {
      dashcards: [
        createMockDashboardCard({
          id: -dashboardId,
          dashboard_id: dashboardId,
          size_x: 5,
          size_y: 20,
          card_id: ORDERS_QUESTION_ID,
          parameter_mappings: [
            {
              parameter_id: mappedFilter.id,
              card_id: ORDERS_QUESTION_ID,
              target: [
                "dimension",
                [
                  "field",
                  PEOPLE.NAME,
                  { "base-type": "type/Text", "source-field": ORDERS.USER_ID },
                ],
              ],
            },
          ],
        }),
      ],
    });
  }

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    prepareAndVisitDashboards();
  });

  it("should not preserve sticky filter behavior and should switch from a parameterized to a non-parameterized dashboard without error (metabase#26230, metabase#27356)", () => {
    cy.findByRole("main").scrollTo("bottom"); // This line is essential for the reproduction!

    cy.button("Toggle sidebar").click();
    cy.findByRole("main")
      .findByDisplayValue(PARAM_DASHBOARD)
      .should("not.be.visible");

    // A transparent bottom border means the param widget is not sticky.
    cy.findByTestId("dashboard-parameters-widget-container").should(
      "not.have.css",
      "border-bottom-color",
      "rgba(0, 0, 0, 0)",
    );

    cy.intercept("GET", "/api/dashboard/*").as("loadDashboard");
    H.MainNavbar.Bookmarks.open();
    H.MainNavbar.Bookmarks.list()
      .findByRole("listitem", { name: PARAM_DASHBOARD_2 })
      .click();
    cy.wait("@loadDashboard");

    cy.findByRole("main")
      .findByDisplayValue(PARAM_DASHBOARD_2)
      .should("be.visible");
    cy.findByTestId("dashboard-parameters-widget-container").should(
      "have.css",
      "border-bottom-color",
      "rgba(0, 0, 0, 0)",
    );

    // Switching from the parameterized dashboard to the non-parameterized one
    // via the navigation sidebar should load cleanly, without erroring
    // (metabase#27356).
    H.openNavigationSidebar();
    H.MainNavbar.Bookmarks.open();
    H.MainNavbar.Bookmarks.list()
      .findByRole("listitem", { name: REGULAR_DASHBOARD })
      .click();
    cy.wait("@loadDashboard");

    cy.findByRole("main")
      .findByDisplayValue(REGULAR_DASHBOARD)
      .should("be.visible");
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("This dashboard is empty");
  });
});

describe("issues 29347, 29346", () => {
  const filterValue = 100;

  const filterDetails = {
    name: "Text",
    slug: "text",
    id: "11d79abe",
    type: "string/=",
    sectionId: "string",
  };

  const questionDetails = {
    query: {
      "source-table": ORDERS_ID,
    },
  };

  const editableDashboardDetails: DashboardDetails = {
    parameters: [filterDetails],
    enable_embedding: true,
    embedding_params: {
      [filterDetails.slug]: "enabled",
    },
  };

  const lockedDashboardDetails: DashboardDetails = {
    parameters: [filterDetails],
    enable_embedding: true,
    embedding_params: {
      [filterDetails.slug]: "locked",
    },
  };

  const getRemappedValue = (fieldValue: RowValue) => {
    return `N${fieldValue}`;
  };

  const addFieldRemapping = (fieldId: FieldId) => {
    cy.request("PUT", `/api/field/${fieldId}`, {
      semantic_type: "type/Category",
    });

    cy.request("POST", `/api/field/${fieldId}/dimension`, {
      name: "Quantity",
      type: "internal",
    });

    cy.request<GetFieldValuesResponse>(
      "GET",
      `/api/field/${fieldId}/values`,
    ).then(({ body: { values } }) => {
      cy.request("POST", `/api/field/${fieldId}/values`, {
        values: values.map(([value]) => [value, getRemappedValue(value)]),
      });
    });
  };

  const createDashboard = ({
    dashboardDetails = editableDashboardDetails,
    alias = "dashboardId",
  } = {}) => {
    H.createQuestionAndDashboard({ questionDetails, dashboardDetails }).then(
      ({ body: { id, card_id, dashboard_id } }) => {
        cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
          dashcards: [
            {
              id,
              card_id,
              row: 0,
              col: 0,
              size_x: 24,
              size_y: 10,
              parameter_mappings: [
                {
                  parameter_id: filterDetails.id,
                  card_id,
                  target: ["dimension", ["field", ORDERS.QUANTITY, null]],
                },
              ],
            },
          ],
        });

        cy.wrap(dashboard_id).as(alias);
      },
    );
  };

  const filterOnRemappedValues = (fieldValue: RowValue) => {
    H.filterWidget().within(() => {
      cy.findByText(filterDetails.name).click();
    });

    H.popover().within(() => {
      cy.findByText(getRemappedValue(fieldValue)).click();
      cy.button("Add filter").click();
    });
  };

  const verifyRemappedValues = (fieldValue: RowValue) => {
    verifyRemappedFilterValues(fieldValue);
    verifyRemappedCardValues(fieldValue);
  };

  const verifyRemappedFilterValues = (fieldValue: RowValue) => {
    H.filterWidget().within(() => {
      cy.findByText(getRemappedValue(fieldValue)).should("be.visible");
    });
  };

  const verifyRemappedCardValues = (fieldValue: RowValue) => {
    H.getDashboardCard().within(() => {
      cy.findAllByText(getRemappedValue(fieldValue)).should("have.length", 2);
    });
  };

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    addFieldRemapping(ORDERS.QUANTITY);
  });

  it("should be able to filter on remapped values in the UI, in the url and in the token (metabase#29347, metabase#29346)", () => {
    cy.intercept("GET", "/api/dashboard/*").as("dashboard");
    cy.intercept("POST", "/api/dashboard/**/card/*/query").as("cardQuery");
    cy.intercept("GET", "/api/public/dashboard/*").as("publicDashboard");
    cy.intercept("GET", "/api/public/dashboard/**/card/*").as(
      "publicCardQuery",
    );
    cy.intercept("GET", "/api/embed/dashboard/*").as("embedDashboard");
    cy.intercept("GET", "/api/embed/dashboard/**/card/*").as("embedCardQuery");

    createDashboard();
    createDashboard({
      dashboardDetails: lockedDashboardDetails,
      alias: "lockedDashboardId",
    });

    cy.log("Regular dashboard");
    H.visitDashboard("@dashboardId");
    cy.wait("@dashboard");
    cy.wait("@cardQuery");

    filterOnRemappedValues(filterValue);
    cy.wait("@cardQuery");

    verifyRemappedValues(filterValue);

    // Clear the last used value so the url value is the only source
    H.clearFilterWidget();
    cy.wait("@cardQuery");

    H.visitDashboard("@dashboardId", {
      params: { [filterDetails.slug]: filterValue },
    });

    cy.wait("@dashboard");
    cy.wait("@cardQuery");

    verifyRemappedValues(filterValue);

    cy.log("Public dashboard");
    cy.get<number>("@dashboardId").then((dashboardId) =>
      H.visitPublicDashboard(dashboardId),
    );
    cy.wait("@publicDashboard");
    cy.wait("@publicCardQuery");

    filterOnRemappedValues(filterValue);
    cy.wait("@publicCardQuery");

    verifyRemappedValues(filterValue);

    cy.location("pathname").then((pathname) =>
      cy.visit(`${pathname}?${filterDetails.slug}=${filterValue}`),
    );
    cy.wait("@publicDashboard");
    cy.wait("@publicCardQuery");

    verifyRemappedValues(filterValue);

    cy.log("Embedded dashboard with an editable parameter");
    cy.get<number>("@dashboardId").then((dashboardId) =>
      H.visitEmbeddedPage({
        resource: { dashboard: dashboardId },
        params: {},
      }),
    );
    cy.wait("@embedDashboard");
    cy.wait("@embedCardQuery");

    filterOnRemappedValues(filterValue);
    cy.wait("@embedCardQuery");

    verifyRemappedValues(filterValue);

    cy.get<number>("@dashboardId").then((dashboardId) => {
      H.visitEmbeddedPage(
        {
          resource: { dashboard: dashboardId },
          params: {},
        },
        {
          setFilters: { [filterDetails.slug]: filterValue },
        },
      );
    });
    cy.wait("@embedDashboard");
    cy.wait("@embedCardQuery");

    verifyRemappedValues(filterValue);

    cy.log("Embedded dashboard with a locked parameter in the token");
    cy.get<number>("@lockedDashboardId").then((dashboardId) => {
      H.visitEmbeddedPage({
        resource: { dashboard: dashboardId },
        params: {
          [filterDetails.slug]: filterValue,
        },
      });
    });
    cy.wait("@embedDashboard");
    cy.wait("@embedCardQuery");

    verifyRemappedCardValues(filterValue);
  });
});

describe("issue 43154", () => {
  const modelDetails: StructuredQuestionDetails = {
    name: "Model",
    type: "model",
    query: {
      "source-table": ORDERS_ID,
      joins: [
        {
          fields: "all",
          alias: "People - User",
          condition: [
            "=",
            ["field", ORDERS.USER_ID, { "base-type": "type/Integer" }],
            [
              "field",
              PEOPLE.ID,
              { "base-type": "type/BigInteger", "join-alias": "People - User" },
            ],
          ],
          "source-table": PEOPLE_ID,
        },
      ],
    },
  };

  const questionDetails = (modelId: CardId): StructuredQuestionDetails => ({
    name: "Question",
    type: "question",
    query: {
      "source-table": `card__${modelId}`,
    },
  });

  const questionWithAggregationDetails = (
    modelId: CardId,
  ): StructuredQuestionDetails => ({
    name: "Question",
    type: "question",
    query: {
      "source-table": `card__${modelId}`,
      aggregation: [["count"]],
    },
  });

  function verifyNestedFilter(
    questionDetails: (modelId: CardId) => StructuredQuestionDetails,
    assertUnfiltered = () => {},
  ) {
    H.createQuestion(modelDetails).then(({ body: model }) => {
      H.createDashboardWithQuestions({
        questions: [questionDetails(model.id)],
      }).then(({ dashboard }) => {
        H.visitDashboard(dashboard.id);
      });
    });

    H.editDashboard();
    H.setFilter("Text or Category", "Is");
    H.getDashboardCard().findByText("Select…").click();
    H.popover().findByText("People - User → Source").click();
    H.saveDashboard();

    assertUnfiltered();
    H.filterWidget().click();
    H.popover().within(() => {
      cy.findByText("Twitter").click();
      cy.button("Add filter").click();
    });
    H.filterWidget().should("contain", "Twitter");
  }

  beforeEach(() => {
    H.restore();
    cy.signInAsNormalUser();
  });

  it("should be able to see field values with a model-based question with and without aggregation (metabase#43154)", () => {
    cy.log("Question without aggregation");
    verifyNestedFilter(questionDetails);

    cy.log("Question with aggregation");
    verifyNestedFilter(questionWithAggregationDetails, () =>
      H.getDashboardCard().findByText("18,760").should("be.visible"),
    );
    H.getDashboardCard().findByText("3,772").should("be.visible");
  });
});

describe("issue 42829", () => {
  const modelDetails: NativeQuestionDetails = {
    name: "SQL model",
    type: "model",
    native: {
      query: "SELECT * FROM PEOPLE",
    },
  };

  const stateFieldDetails = {
    id: PEOPLE.STATE,
    display_name: "State",
    semantic_type: "type/State",
  };

  const getQuestionDetails = (modelId: CardId): StructuredQuestionDetails => ({
    name: "SQL model-based question",
    type: "question",
    query: {
      "source-table": `card__${modelId}`,
      aggregation: [
        ["distinct", ["field", "STATE", { "base-type": "type/Text" }]],
      ],
    },
    display: "scalar",
  });

  const parameterDetails = {
    name: "State",
    slug: "state",
    id: "5aefc725",
    type: "string/=",
    sectionId: "location",
  };

  const dashboardDetails: DashboardDetails = {
    parameters: [parameterDetails],
    enable_embedding: true,
    embedding_params: {
      [parameterDetails.slug]: "enabled",
    },
  };

  const getParameterMapping = (
    questionId: CardId,
  ): DashboardParameterMapping => ({
    parameter_id: parameterDetails.id,
    card_id: questionId,
    target: ["dimension", ["field", "STATE", { "base-type": "type/Text" }]],
  });

  function filterAndVerifyResults() {
    H.filterWidget().click();
    H.popover().within(() => {
      cy.findByText("AK").click();
      cy.findByText("AR").click();
      cy.button("Add filter").click();
    });
    H.getDashboardCard().findByTestId("scalar-value").should("have.text", "2");
  }

  function drillAndVerifyResults() {
    H.getDashboardCard().findByText("SQL model-based question").click();
    cy.findByTestId("qb-filters-panel").findByText("State is 2 selections");
    cy.findByTestId("scalar-value").should("have.text", "2");
  }

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    H.createNativeQuestion(modelDetails).then(({ body: model }) => {
      // populate result_metadata
      cy.request("POST", `/api/card/${model.id}/query`);
      H.setModelMetadata(model.id, (field: Field) => {
        if (field.display_name === "STATE") {
          return { ...field, ...stateFieldDetails };
        }
        return field;
      });
      H.createDashboardWithQuestions({
        dashboardDetails,
        questions: [getQuestionDetails(model.id)],
      }).then(({ dashboard, questions: [question] }) => {
        H.updateDashboardCards({
          dashboard_id: dashboard.id,
          cards: [
            {
              card_id: question.id,
              parameter_mappings: [getParameterMapping(question.id)],
            },
          ],
        });
        cy.wrap(dashboard.id).as("dashboardId");
      });
    });
  });

  it("should be able to get field values coming from a sql model-based question in regular, public and embedded dashboards (metabase#42829)", () => {
    cy.log("regular dashboard");
    H.visitDashboard("@dashboardId");
    filterAndVerifyResults();
    drillAndVerifyResults();

    cy.log("public dashboard");
    cy.get<number>("@dashboardId").then((dashboardId) =>
      H.visitPublicDashboard(dashboardId),
    );
    filterAndVerifyResults();

    cy.log("embedded dashboard");
    cy.get<number>("@dashboardId").then((dashboardId) =>
      H.visitEmbeddedPage({
        resource: { dashboard: dashboardId },
        params: {},
      }),
    );
    filterAndVerifyResults();
  });
});
