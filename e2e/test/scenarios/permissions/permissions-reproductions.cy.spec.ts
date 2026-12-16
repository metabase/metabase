const { H } = cy;
import { SAMPLE_DB_ID, USERS, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  ADMIN_PERSONAL_COLLECTION_ID,
  FIRST_COLLECTION_ID,
  NOCOLLECTION_USER_ID,
  NODATA_USER_ID,
  ORDERS_DASHBOARD_DASHCARD_ID,
  ORDERS_DASHBOARD_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import type { NativeQuestionDetails } from "e2e/support/helpers";
import type { Collection } from "metabase-types/api";
import { DataPermission, DataPermissionValue } from "metabase-types/api";

const { ALL_USERS_GROUP, DATA_GROUP, COLLECTION_GROUP } = USER_GROUPS;
const { ORDERS_ID, PRODUCTS, PRODUCTS_ID } = SAMPLE_DATABASE;
const { nocollection } = USERS;

const PG_DB_ID = 2;

describe("scenarios > permissions", () => {
  beforeEach(H.restore);

  const PATHS = [
    `/dashboard/${ORDERS_DASHBOARD_ID}`,
    `/question/${ORDERS_QUESTION_ID}`,
    `/collection/${ADMIN_PERSONAL_COLLECTION_ID}`,
    "/admin",
  ];

  it("should display the permissions screen on pages the user can't access, and not allow running adhoc native questions", () => {
    cy.signIn("none");

    PATHS.forEach((path) => {
      cy.log(path);
      cy.visit(path);
      checkUnauthorized();
    });

    cy.log("adhoc native question");
    H.visitQuestionAdhoc(
      {
        display: "scalar",
        dataset_query: {
          type: "native",
          native: {
            query: "SELECT 1",
          },
          database: SAMPLE_DB_ID,
        },
      },
      { autorun: false },
    );

    cy.findByTestId("native-query-editor-container")
      .findByTestId("run-button")
      .should("be.visible")
      .and("be.disabled");
  });
});

const checkUnauthorized = () => {
  cy.icon("key").should("be.visible");
  cy.findByText("Sorry, you don’t have permission to see that.").should(
    "be.visible",
  );
};

describe("impersonated permission", { tags: "@external" }, () => {
  describe("admins", () => {
    describe("impersonated users", () => {
      const setImpersonatedPermission = () => {
        cy.updatePermissionsGraph(
          {
            [ALL_USERS_GROUP]: {
              1: {
                [DataPermission.VIEW_DATA]: DataPermissionValue.UNRESTRICTED,
                [DataPermission.CREATE_QUERIES]:
                  DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
              },
              [PG_DB_ID]: {
                [DataPermission.VIEW_DATA]: DataPermissionValue.IMPERSONATED,
                [DataPermission.CREATE_QUERIES]:
                  DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
              },
            },
            [COLLECTION_GROUP]: {
              1: { [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED },
              [PG_DB_ID]: {
                [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
              },
            },
          },
          [
            {
              db_id: PG_DB_ID,
              group_id: ALL_USERS_GROUP,
              attribute: "role",
            },
          ],
        );
      };

      beforeEach(() => {
        H.restore("postgres-12");
        H.createTestRoles({ type: "postgres" });
        cy.signInAsAdmin();
        H.activateToken("pro-self-hosted");

        setImpersonatedPermission();
      });

      it("have limited access, and caching does not circumvent it", () => {
        cy.signInAsImpersonatedUser();

        cy.visit(`/browse/databases/${PG_DB_ID}`);

        // No access through the visual query builder
        cy.get("main").within(() => {
          cy.findByText("Reviews").click();
          cy.findByText("There was a problem with your question");
          cy.findByText("Show error details").click();
          cy.findByText("ERROR: permission denied for table reviews");
        });

        // Has access to allowed tables
        cy.visit(`/browse/databases/${PG_DB_ID}`);

        cy.get("main").findByText("Orders").click();
        cy.findAllByTestId("header-cell").contains("Subtotal");

        cy.reload();

        // No access through the native query builder
        H.startNewNativeQuestion();

        cy.findByTestId("gui-builder-data").click();
        cy.findByLabelText("QA Postgres12").click();
        H.NativeEditor.type("select * from reviews");
        H.runNativeQuery();

        cy.findByTestId("query-builder-main").within(() => {
          cy.findByText("An error occurred in your query");
          cy.findByText("ERROR: permission denied for table reviews");
        });

        // Has access to other tables
        H.NativeEditor.type("{selectall}{backspace}", { delay: 50 }).type(
          "select * from orders",
        );

        H.runNativeQuery();

        cy.findAllByTestId("header-cell").contains("subtotal");

        cy.log("Caching should not circumvent impersonation permissions");
        cy.signInAsAdmin();
        cy.visit("/");

        cy.log(
          "create a question for a table the impersonated user does not have access to",
        );
        H.startNewNativeQuestion();
        cy.findByTestId("gui-builder-data").click();
        cy.findByLabelText("QA Postgres12").click();
        H.NativeEditor.type("select * from reviews");
        H.runNativeQuery();
        H.saveQuestion("foo", undefined, {
          path: ["Our analytics", "First collection"],
          select: true,
        });

        cy.log("configure caching");
        H.openQuestionActions("Edit settings");
        cy.findByLabelText("When to get new results").click();
        H.cacheStrategySidesheet()
          .findByText(/Caching settings/)
          .should("be.visible");
        H.selectCacheStrategy(/Duration/);
        H.fillCacheDuration(24);
        H.cacheStrategySidesheet()
          .findByRole("button", { name: /Save/ })
          .click();

        cy.log("prime and assert results are cached");
        cy.intercept("POST", "/api/card/*/query").as("query");
        cy.reload(); // load once to warm cache
        cy.findAllByTestId("header-cell").contains("reviewer");
        cy.wait("@query").then(({ response }) => {
          expect(response?.body.cached).to.equal(null);
        });
        cy.reload(); // load again to hit cache
        cy.findAllByTestId("header-cell").contains("reviewer");
        cy.wait("@query").then(({ response }) => {
          expect(response?.body.cached).to.be.a("string");
        });

        cy.log("switch to impersonated user");
        cy.signOut();
        cy.signInAsImpersonatedUser();
        cy.reload();
        // wait for the reloaded query to return before asserting the error UI,
        // since under load the page can outlast the default assertion timeout
        cy.wait("@query");

        cy.log("check that impersonation enforcement occurrs");
        cy.findByTestId("query-builder-main").within(() => {
          cy.findByText("An error occurred in your query");
          cy.findByText("ERROR: permission denied for table reviews");
        });
      });
    });
  });
});

describe("issue 14873", { tags: "@external" }, () => {
  beforeEach(() => {
    H.restore("postgres-12");
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    // Update basic permissions (the same starting "state" as we have for the "Sample Database")
    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: {
        [PG_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
          [DataPermission.CREATE_QUERIES]: DataPermissionValue.NO,
        },
      },
      [DATA_GROUP]: {
        [PG_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.UNRESTRICTED,
          [DataPermission.CREATE_QUERIES]:
            DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
        },
      },
      [COLLECTION_GROUP]: {
        [PG_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
          [DataPermission.CREATE_QUERIES]: DataPermissionValue.NO,
        },
      },
    });
  });

  it("should handle the use of `regexExtract` in a sandboxed table (metabase#14873)", () => {
    const CC_NAME = "Firstname";
    // We need ultra-wide screen to avoid scrolling (custom column is rendered at the last position)
    cy.viewport(2200, 1200);

    H.withDatabase(PG_DB_ID, ({ PEOPLE, PEOPLE_ID }) => {
      // Question with a custom column created with `regextract`
      H.createQuestion({
        name: "14873",
        query: {
          "source-table": PEOPLE_ID,
          expressions: {
            [CC_NAME]: [
              "regex-match-first",
              ["field-id", PEOPLE.NAME],
              "^[A-Za-z]+",
            ],
          },
        },
        database: PG_DB_ID,
      }).then(({ body: { id: QUESTION_ID } }) => {
        cy.sandboxTable({
          table_id: PEOPLE_ID,
          attribute_remappings: {
            attr_uid: ["dimension", ["field", PEOPLE.ID, null]],
          },
        });

        cy.signOut();
        cy.signInAsSandboxedUser();

        H.visitQuestion(QUESTION_ID);

        cy.findByText(CC_NAME);
        cy.findByText(/^Hudson$/);
        H.assertQueryBuilderRowCount(1); // test that user is sandboxed - normal users has over 2000 rows
        H.assertDatasetReqIsSandboxed({
          requestAlias: `@cardQuery${QUESTION_ID}`,
        });
      });
    });
  });
});

describe("issue 19603", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();

    // Archive second collection (nested under the first one)
    cy.request<Collection[]>("GET", "/api/collection/").then(({ body }) => {
      const secondCollection = body.find(
        (collection) => collection.slug === "second_collection",
      );
      if (!secondCollection) {
        throw new Error("Second collection not found");
      }

      H.archiveCollection(secondCollection.id);
    });
  });

  it("archived subcollection should not show up in permissions (metabase#19603)", () => {
    cy.visit("/admin/permissions/collections");

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("First collection").click();
    cy.url().should(
      "include",
      `/admin/permissions/collections/${FIRST_COLLECTION_ID}`,
    );
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Second collection").should("not.exist");
  });
});

describe("issue 20436", () => {
  const url = `/admin/permissions/data/group/${ALL_USERS_GROUP}`;
  const CREATE_QUERIES_PERMISSION_INDEX = 1;

  function changePermissions(from: string, to: string) {
    cy.findAllByText(from).first().click();

    H.popover().contains(to).click();
  }

  function saveChanges() {
    cy.button("Save changes").click();
    cy.button("Yes").click();
  }

  beforeEach(() => {
    cy.intercept("PUT", "/api/permissions/graph").as("updatePermissions");

    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: {
        1: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.UNRESTRICTED,
          [DataPermission.CREATE_QUERIES]: DataPermissionValue.QUERY_BUILDER,
        },
      },
    });
  });

  it("should display correct permissions on the database level after changes on the table level (metabase#20436)", () => {
    cy.visit(url);

    cy.findByTestId("permission-table").within(() => {
      cy.findByText("Query builder only").click();
    });

    H.popover().within(() => {
      cy.findByText("Granular").click();
    });

    // Change the permission levels for ANY of the tables - it doesn't matter which one
    changePermissions("Query builder only", "No");

    saveChanges();
    cy.wait("@updatePermissions");

    // Now turn it back to previous value
    changePermissions("No", "Query builder only");

    saveChanges();
    cy.wait("@updatePermissions");

    cy.visit(url);
    H.assertPermissionForItem(
      "Sample Database",
      CREATE_QUERIES_PERMISSION_INDEX,
      "Query builder only",
    );
  });
});

describe("users without data permissions (metabase#22447, metabase#22449, metabase#22450)", () => {
  beforeEach(() => {
    H.restore();
  });

  it("should let users without data permissions view but not save questions, and show permission errors when data is blocked", () => {
    cy.signIn("nodata");

    H.visitQuestion(ORDERS_QUESTION_ID);
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.contains("February 11, 2028, 9:40 PM"); // check that the data loads

    H.queryBuilderFooter().findByText("Visualization").click();
    H.leftSidebar().within(() => {
      cy.findByTestId("more-charts-toggle").click();
      cy.icon("line").click();
    });

    cy.findByTestId("qb-save-button").should("have.attr", "data-disabled");

    cy.log("blocked data permissions");
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: {
        [SAMPLE_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
        },
      },
      [COLLECTION_GROUP]: {
        [SAMPLE_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
        },
      },
    });

    cy.signIn("nodata");

    H.visitQuestion(ORDERS_QUESTION_ID);

    H.queryBuilderMain()
      .findByText("Sorry, you don't have permission to run this query.")
      .should("be.visible");

    H.visitDashboard(ORDERS_DASHBOARD_ID);
    H.getDashboardCard()
      .findByText("Sorry, you don't have permission to see this card.")
      .should("be.visible");
  });
});

describe("issue 22473", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.setupSMTP();
  });

  it("nocollection user should be able to view and unsubscribe themselves from a subscription", () => {
    H.createDashboardSubscription({
      dashboard_id: ORDERS_DASHBOARD_ID,
      dashcards: [
        {
          card_id: ORDERS_QUESTION_ID,
          dashboard_card_id: ORDERS_DASHBOARD_DASHCARD_ID,
          include_csv: false,
          include_xls: false,
        },
      ],
      handler: {
        channel_type: "channel/email",
        recipients: [
          {
            type: "notification-recipient/user",
            user_id: NOCOLLECTION_USER_ID,
            details: null,
          },
        ],
      },
    });

    cy.signIn("nocollection");
    cy.visit("/account/notifications");

    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Orders in a dashboard").should("exist");
    cy.findByTestId("notifications-list").within(() => {
      cy.findByLabelText("close icon").click();
    });
    H.modal().within(() => {
      cy.button("Unsubscribe").click();
    });
    // eslint-disable-next-line metabase/no-unscoped-text-selectors -- deprecated usage
    cy.findByText("Orders in a dashboard").should("not.exist");
  });
});

describe("issue 22695 ", () => {
  function assert() {
    cy.visit("/");

    H.commandPaletteSearch("S");
    cy.wait("@searchResults");

    cy.findAllByTestId("search-result-item-name")
      .should("have.length.above", 0)
      .and("not.contain", "Sample Database");
  }

  beforeEach(() => {
    cy.intercept("GET", "/api/search?*").as("searchResults");

    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: {
        [SAMPLE_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
        },
      },
      [DATA_GROUP]: {
        [SAMPLE_DB_ID]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
        },
      },
    });
  });

  // https://github.com/metabase/metaboat/issues/159
  it("should not expose database names to which the user has no access permissions (metabase#22695)", () => {
    // Nocollection user belongs to a "data" group which we blocked for this repro,
    // but they have access to data otherwise (as name suggests)
    cy.signIn("nocollection");
    assert();

    cy.signOut();

    // Nodata user belongs to the group that has access to collections,
    // but has no-self-service data permissions
    cy.signIn("nodata");
    assert();
  });
});

describe("issue 22726", () => {
  beforeEach(() => {
    cy.intercept("POST", "/api/card").as("createCard");

    H.restore();
    cy.signInAsAdmin();

    // Let's give all users a read only access to "Our analytics"
    cy.updateCollectionGraph({
      [ALL_USERS_GROUP]: { root: "read" },
    });

    cy.signIn("nocollection");
  });

  it("should offer to duplicate a question in a view-only collection (metabase#22726)", () => {
    H.visitQuestion(ORDERS_QUESTION_ID);

    H.openQuestionActions();
    H.popover().findByText("Duplicate").click();
    cy.findByTextEnsureVisible(
      `${H.getFullName(nocollection)}'s Personal Collection`,
    );

    cy.button("Duplicate").click();
    cy.wait("@createCard").its("response.statusCode").should("eq", 200);
  });
});

describe("issue 24966", () => {
  const sandboxingQuestion: NativeQuestionDetails = {
    name: "geadsfasd",
    native: {
      query:
        "select products.category,PRODUCTS.title from PRODUCTS where true [[AND products.CATEGORY = {{category}}]]",
      "template-tags": {
        category: {
          id: "411b40bb-1374-9787-6ffb-20604df56d73",
          name: "category",
          "display-name": "Category",
          type: "text",
        },
      },
    },
    parameters: [
      {
        id: "411b40bb-1374-9787-6ffb-20604df56d73",
        type: "category",
        target: ["variable", ["template-tag", "category"]],
        name: "Category",
        slug: "category",
      },
    ],
  };

  const dashboardFilter = {
    name: "Text",
    slug: "text",
    id: "ec00b255",
    type: "string/=",
    sectionId: "string",
  };

  const dashboardDetails = { parameters: [dashboardFilter] };

  const allCategories = ["Doohickey", "Gadget", "Gizmo", "Widget"];

  function verifyCategoryList(visibleCategories: string[]) {
    H.popover().within(() => {
      visibleCategories.forEach((value) => {
        cy.findByText(value).should("be.visible");
      });
      allCategories
        .filter((value) => !visibleCategories.includes(value))
        .forEach((value) => {
          cy.findByText(value).should("not.exist");
        });
    });
  }

  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.blockUserGroupPermissions(USER_GROUPS.ALL_USERS_GROUP);

    // Add user attribute to existing user
    cy.request("PUT", `/api/user/${NODATA_USER_ID}`, {
      login_attributes: { attr_cat: "Gizmo" },
    });

    H.createNativeQuestion(sandboxingQuestion).then(({ body: { id } }) => {
      H.visitQuestion(id);

      cy.sandboxTable({
        table_id: PRODUCTS_ID,
        card_id: id,
        attribute_remappings: {
          attr_cat: ["variable", ["template-tag", "category"]],
        },
      });
    });

    // Add the saved products table to the dashboard
    H.createQuestionAndDashboard({
      questionDetails: {
        query: {
          "source-table": PRODUCTS_ID,
          limit: 10,
        },
      },
      dashboardDetails,
    }).then(({ body: { id, card_id, dashboard_id } }) => {
      cy.wrap(dashboard_id).as("dashboardId");
      cy.wrap(id).as("dashcardId");

      // Connect the filter to the card
      cy.request("PUT", `/api/dashboard/${dashboard_id}`, {
        dashcards: [
          {
            id,
            card_id,
            col: 0,
            row: 0,
            size_x: 16,
            size_y: 8,
            parameter_mappings: [
              {
                parameter_id: dashboardFilter.id,
                card_id,
                target: ["dimension", ["field", PRODUCTS.CATEGORY, null]],
              },
            ],
          },
        ],
      });
    });
  });

  it("should correctly fetch field values for a filter when native question is used for sandboxing (metabase#24966)", () => {
    cy.signIn("nodata");
    H.visitDashboard("@dashboardId");
    H.filterWidget().click();
    verifyCategoryList(["Gizmo"]);
    cy.findByLabelText("Gizmo").click();
    cy.button("Add filter").click();
    cy.location("search").should("eq", "?text=Gizmo");

    cy.signInAsSandboxedUser();
    H.visitDashboard("@dashboardId");
    H.filterWidget().click();
    verifyCategoryList(["Widget"]);
    cy.findByLabelText("Widget").click();
    cy.button("Add filter").click();
    cy.location("search").should("eq", "?text=Widget");
    cy.get("@dashcardId").then((id) => {
      H.assertDatasetReqIsSandboxed({ requestAlias: `@dashcardQuery${id}` });
    });
  });
});

describe("issue 76710", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: {
        [SAMPLE_DB_ID]: {
          [DataPermission.VIEW_DATA]: {
            PUBLIC: {
              [ORDERS_ID]: DataPermissionValue.UNRESTRICTED,
              [PRODUCTS_ID]: DataPermissionValue.BLOCKED,
            },
          },
          [DataPermission.CREATE_QUERIES]: {
            PUBLIC: {
              [ORDERS_ID]: DataPermissionValue.QUERY_BUILDER,
            },
          },
        },
      },
    });
  });

  it("can view a table whose foreign key targets a table the user can't access (metabase#76710)", () => {
    cy.intercept("GET", `/api/field/${PRODUCTS.ID}`).as("fkTargetField");
    cy.signIn("none");
    cy.visit(`/table/${ORDERS_ID}`);
    cy.wait("@fkTargetField").its("response.statusCode").should("eq", 403);
    H.tableInteractive().should("be.visible");
    H.tableHeaderColumn("Product ID").should("be.visible");
  });
});
