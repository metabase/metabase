const { H } = cy;
import { SAMPLE_DB_ID, USERS, USER_GROUPS } from "e2e/support/cypress_data";
import {
  ADMIN_PERSONAL_COLLECTION_ID,
  ORDERS_BY_YEAR_QUESTION_ID,
  ORDERS_COUNT_QUESTION_ID,
  ORDERS_DASHBOARD_ID,
  ORDERS_QUESTION_ID,
} from "e2e/support/cypress_sample_instance_data";
import {
  createMockDashboardCard,
  createMockDocument,
} from "metabase-types/api/mocks";

const { admin } = USERS;
const { ALL_USERS_GROUP } = USER_GROUPS;

const TAB_1 = {
  id: 1,
  name: "Tab 1",
};

const TAB_2 = {
  id: 2,
  name: "Tab 2",
};

const TAB_3 = {
  id: 3,
  name: "Tab 3",
};

const TAB_4 = {
  id: 4,
  name: "Tab 4",
};

/**
 * When keys are pressed too fast redux won't have enough time to update the state,
 * so conditions in subsequently called event handlers may not have been updated yet.
 */
const REAL_PRESS_DELAY = 1;

describe("command palette", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should render a searchable command palette", () => {
    // we return a list of entities in a specific order to avoid flakiness. "recency" score can sometimes cause the order to change and fail the test
    cy.intercept(
      "GET",
      "**/search?q=Company&context=command-palette&include_dashboard_questions=true&limit=20",
      (req) => {
        req.reply((res) => {
          const orderedNames = ["Products", "Orders", "Reviews", "People"];
          res.body.data = res.body.data.sort((a, b) => {
            return orderedNames.indexOf(a.name) - orderedNames.indexOf(b.name);
          });
          return res.body;
        });
      },
    );

    // //Add a description for a check
    cy.request("PUT", `/api/card/${ORDERS_COUNT_QUESTION_ID}`, {
      description: "The best question",
    });

    // Create a document so that it appears in the recents list. It goes first so
    // the dashboard below stays the most recent, and therefore selected, entry.
    cy.request(
      "POST",
      "/api/document",
      createMockDocument({ collection_id: ADMIN_PERSONAL_COLLECTION_ID }),
    );

    //Request to have an item in the recents list
    cy.request(`/api/dashboard/${ORDERS_DASHBOARD_ID}`);

    cy.visit("/");

    cy.findByRole("button", { name: /search/i }).click();
    H.commandPalette().should("be.visible");
    cy.findByRole("option", { name: "Orders in a dashboard" }).should(
      "have.attr",
      "aria-selected",
      "true",
    );

    // UXW-1786
    cy.findByRole("option", { name: "Test Document" }).should(
      "contain.text",
      "Bobby Tables's Personal Collection",
    );

    H.closeCommandPalette();
    H.commandPalette().should("not.exist");

    cy.log("open the command palette with keybinding");
    H.openCommandPalette();
    H.commandPalette().within(() => {
      H.commandPaletteInput().should("be.visible");

      cy.log("Should show recent items");
      cy.findByRole("option", { name: "Orders in a dashboard" }).should(
        "contain.text",
        "Our analytics",
      );

      cy.log("Should search entities");
      H.commandPaletteInput().type("Orders, Count");

      cy.findByRole("option", { name: "Orders, Count" })
        .should("contain.text", "Our analytics")
        .should("contain.text", "The best question");

      // Since the command palette list is virtualized, we will search for a few
      // to ensure they're reachable
      H.commandPaletteInput().clear().type("People");
      cy.findByRole("option", { name: "People" }).should("be.visible");

      H.commandPaletteInput().clear().type("Uploads");
      cy.findByRole("option", { name: "Settings - Uploads" }).should(
        "be.visible",
      );

      // Check that we are not filtering search results by action name
      H.commandPaletteInput().clear().type("Company");
      cy.findByRole("option", { name: /View and filter/ }).should("be.visible");
      cy.findByRole("option", { name: "Products" }).should(
        "have.attr",
        "aria-selected",
        "true",
      );
      cy.findByRole("option", { name: "People" }).should("be.visible");
      cy.findByRole("option", { name: "Reviews" }).should("be.visible");

      cy.log("search results render in the order the API returned them");
      // Registered here, not at the top of the test: the alias yields the last
      // matching request, and the searches above would shadow this one.
      cy.intercept("/api/search?*").as("searchData");
      H.commandPaletteInput().clear().type("Cou");
      cy.wait("@searchData");
      cy.findByText("Loading...").should("not.exist");

      cy.get("@searchData").then(({ response }) => {
        const results = response.body.data;

        cy.findAllByRole("option")
          // filter out unrelated items, keep only options with data
          .invoke("slice", 3)
          .should("have.length", results.length)
          .each(($option, index) => {
            cy.wrap($option).should("contain", results[index].name);
          });
      });
    });

    cy.log("We can close the command palette using escape");
    H.closeCommandPalette();
    H.commandPalette().should("not.exist");

    H.openCommandPalette();

    H.commandPalette()
      .findByRole("option", { name: "Orders in a dashboard" })
      .should("have.attr", "aria-selected", "true");

    H.commandPaletteInput().type("New");
    H.commandPalette()
      .findByText(/loading/i)
      .should("not.exist");
    H.commandPalette().findByText("No results for “New”").should("be.visible");

    cy.log("the virtualized list is navigable by keyboard");
    H.commandPalette()
      .findByRole("option", { name: "New question" })
      .should("have.attr", "aria-selected", "true");

    cy.wait(100); // pressing page down too fast does nothing
    H.pressPageDown();
    H.commandPalette()
      .findByRole("option", { name: "New collection" })
      .should("have.attr", "aria-selected", "true");

    H.pressPageUp();
    H.commandPalette()
      .findByRole("option", { name: "New question" })
      .should("have.attr", "aria-selected", "true");

    cy.log("a page is shorter than the list, so End and Home go further");
    H.commandPaletteInput().clear().type("Orders");
    // Until the new results come, the list still shows those of the last query.
    H.commandPalette().findByText("No results for “New”").should("not.exist");
    H.commandPalette()
      .findAllByRole("option")
      .should("have.length.greaterThan", 6);
    const selectedOptionIndex = () =>
      H.commandPalette()
        .findAllByRole("option")
        .then(($options) =>
          $options
            .toArray()
            .findIndex(
              (option) => option.getAttribute("aria-selected") === "true",
            ),
        );
    const lastOptionIndex = () =>
      H.commandPalette()
        .findAllByRole("option")
        .then(($options) => $options.length - 1);

    selectedOptionIndex().then((firstIndex) => {
      cy.wait(100);
      H.pressPageDown();
      selectedOptionIndex().then((pageDownIndex) => {
        expect(pageDownIndex).to.be.greaterThan(firstIndex);

        H.pressEnd();
        selectedOptionIndex().then((endIndex) => {
          expect(endIndex).to.be.greaterThan(pageDownIndex);
          lastOptionIndex().should("eq", endIndex);

          H.pressPageUp();
          selectedOptionIndex().then((pageUpIndex) => {
            expect(pageUpIndex).to.be.lessThan(endIndex);
            expect(pageUpIndex).to.be.greaterThan(firstIndex);

            H.pressHome();
            selectedOptionIndex().should("eq", firstIndex);
          });
        });
      });
    });
  });

  it("should render admin links for non-admins that have specific privileges", () => {
    cy.log("setup permissions");

    H.activateToken("pro-self-hosted");

    H.updateAdvancedPermissionsGraph({
      [ALL_USERS_GROUP]: { setting: "yes", monitoring: "yes" },
    });

    cy.request("GET", "/api/permissions/graph").then(
      ({ body: { groups, revision } }) => {
        cy.request("PUT", "/api/permissions/graph", {
          revision,
          groups: {
            ...groups,
            [ALL_USERS_GROUP]: {
              ...groups[ALL_USERS_GROUP],
              [SAMPLE_DB_ID]: {
                ...groups[ALL_USERS_GROUP]?.[SAMPLE_DB_ID],
                // "Manage table metadata" and "Manage database"
                "data-model": { schemas: "all" },
                details: "yes",
              },
            },
          },
        });
      },
    );

    cy.signInAsNormalUser();

    cy.visit("/");
    cy.findByTestId("home-page")
      .findByText(/see what metabase can do/i)
      .should("exist");

    H.openCommandPalette();
    H.commandPalette().within(() => {
      // Settings Pages
      H.commandPaletteInput().type("Settings -");
      cy.log(
        "check user with settings permissions see non-admin restricted settings links",
      );
      H.commandPaletteAction("Settings - General").should("be.visible");
      H.commandPaletteAction("Settings - Setup").should("not.exist");
      H.commandPaletteInput().clear();

      // Monitor tools live outside the Admin command-palette links
      H.commandPaletteInput().clear().type("tool");
      H.commandPaletteAction("Tools").should("not.exist");
      H.commandPaletteInput().clear();

      //Database and table metadata

      H.commandPaletteInput().type("data");
      H.commandPaletteAction("Databases").should("be.visible");
      H.commandPaletteInput().clear().type("tabl");
      H.commandPaletteAction("Table Metadata").should("be.visible");
      H.commandPaletteInput().clear();

      cy.log("should not see other admin links");
      H.commandPaletteInput().type("Performance");
      H.commandPaletteAction("Performance").should("not.exist");
    });
  });

  it("should link to the API documentation and to MCP settings instead of searching the docs", () => {
    cy.visit("/");
    H.commandPaletteButton().click();
    H.commandPalette().should("be.visible");

    cy.log("there is no documentation search section");
    H.commandPaletteInput().type("kittens");
    H.commandPalette()
      .findByText("No results for “kittens”")
      .should("be.visible");
    H.commandPalette().findByText("Metabase documentation").should("not.exist");

    cy.log("'api' links to the instance's API documentation");
    H.commandPaletteInput().clear().type("api");
    H.commandPaletteAction("API documentation")
      .findByRole("link")
      .should("have.attr", "target", "_blank")
      .invoke("attr", "href")
      .should("eq", `${Cypress.config("baseUrl")}/api/docs/`)
      .then((href) => {
        cy.request(href).its("status").should("eq", 200);
      });

    cy.log("'mcp' links to the MCP settings page");
    H.commandPaletteInput().clear().type("mcp");
    H.commandPaletteAction("AI - MCP").click();
    cy.location("pathname").should("eq", "/admin/metabot/mcp");
    // Mantine hides the switch's input, so it is never "visible".
    H.main().findByRole("switch", { name: "MCP server" }).should("exist");
  });

  it("should not be accessible when doing full app embedding", () => {
    H.visitFullAppEmbeddingUrl({
      url: "/",
      qs: {
        top_nav: true,
        search: true,
      },
    });

    cy.findByPlaceholderText("Search…").should("be.visible").click();
    cy.findByRole("button", { name: / \+ K/ }).should("not.exist");

    cy.get("body").type("{esc}");

    H.openCommandPalette();
    H.commandPalette().should("not.exist");
  });

  it("should not be accessible when a user is not logged in", () => {
    cy.intercept("GET", "/api/search**").as("search");
    cy.intercept("GET", "/api/database").as("database");

    cy.signOut();
    cy.visit("/");

    cy.findByRole("heading", { name: "Sign in to Metabase" });

    H.openCommandPalette();
    H.commandPalette().should("not.exist");

    cy.get("@database").should("be.null");
    cy.get("@search").should("be.null");

    cy.findByLabelText(/Email address/).type(admin.email);
    cy.findByLabelText("Password").type(admin.password);
    cy.button("Sign in").click();
    cy.findByTestId("greeting-message").should("be.visible");

    // The palette stays disabled until its own effect sees the logged-in user,
    // and the greeting renders independently of the app bar, so wait for the
    // shell that hosts the palette before reaching for the keybinding.
    H.commandPaletteButton().should("be.visible");
    H.openCommandPalette();
    H.commandPalette().should("be.visible");
  });
});

describe("shortcuts", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
  });

  it("should navigate to seeded destinations and report to snowplow", () => {
    H.resetSnowplow();
    H.enableTracking();

    cy.visit("/");
    cy.findByTestId("home-page")
      .findByTestId("loading-indicator")
      .should("not.exist");

    cy.log("the shortcuts modal is reachable from the help menu");
    H.getProfileLink().click();
    H.popover().findByText("Help").click();
    H.getHelpSubmenu().findByText("Keyboard shortcuts").click();
    H.shortcutModal().should("be.visible");
    cy.realPress("Escape");
    H.shortcutModal().should("not.exist");
    H.navigationSidebar().should("be.visible");

    // Each destination is anchored on rendered content, not just the URL: the
    // pathname changes when the route transition starts, and a chord pressed
    // while the next page is still mounting is dropped.
    cy.realPress("g").realPress("p");
    cy.location("pathname").should(
      "equal",
      `/collection/${ADMIN_PERSONAL_COLLECTION_ID}`,
    );
    cy.findByTestId("collection-name-heading").should(
      "contain.text",
      "Bobby Tables's Personal Collection",
    );

    cy.realPress("g").realPress("t");
    cy.location("pathname").should("equal", "/trash");
    cy.findByTestId("collection-name-heading").should("contain.text", "Trash");

    cy.realPress("g").realPress("s");
    cy.location("pathname").should("match", /^\/data-studio/);
    H.DataStudio.nav().should("be.visible");

    H.expectUnstructuredSnowplowEvent({
      event: "keyboard_shortcut_performed",
      event_detail: "navigate-trash",
    });
  });

  it(
    "should not fire shortcuts while a modal holds focus (ADM 658)",
    { tags: ["@actions"] },
    () => {
      H.setActionsEnabledForDB(SAMPLE_DB_ID);

      cy.visit("/");
      cy.findByTestId("home-page")
        .findByTestId("loading-indicator")
        .should("not.exist");
      H.navigationSidebar().should("be.visible");

      cy.log("Mantine modals");
      H.startNewCollectionFromSidebar();
      cy.findByTestId("new-collection-modal")
        .should("be.visible")
        .findByLabelText(/collection it's saved in/i)
        .click();

      // Remove focus
      H.entityPickerModal().findByRole("heading").click();

      cy.realPress("[");
      H.navigationSidebar().should("be.visible");
      cy.realPress("Escape");
      H.entityPickerModal().should("not.exist");

      cy.realPress("[");
      H.navigationSidebar().should("be.visible");
      cy.realPress("Escape");
      cy.findByTestId("new-collection-modal").should("not.exist");

      cy.log("Legacy modals");
      H.startNewAction();

      // Remove focus
      H.modal()
        .findByText(/Build custom forms/)
        .click();

      cy.realPress("[");
      H.navigationSidebar().should("be.visible");
      cy.realPress("Escape");
      cy.findByTestId("action-creator").should("not.exist");

      cy.log("the shortcut works again once no modal holds focus");
      cy.realPress("[");
      H.navigationSidebar().should("not.be.visible");
    },
  );

  it("should support dashboard shortcuts", () => {
    cy.intercept("POST", "/api/bookmark/dashboard/*").as("bookmarkDashboard");
    cy.intercept("DELETE", "/api/bookmark/dashboard/*").as(
      "unbookmarkDashboard",
    );

    H.createDashboardWithTabs({
      tabs: [TAB_1, TAB_2, TAB_3, TAB_4],
      dashcards: [
        createMockDashboardCard({
          id: -1,
          card_id: ORDERS_QUESTION_ID,
          dashboard_tab_id: TAB_1.id,
        }),
        createMockDashboardCard({
          id: -2,
          card_id: ORDERS_QUESTION_ID,
          dashboard_tab_id: TAB_2.id,
        }),
        createMockDashboardCard({
          id: -3,
          card_id: ORDERS_QUESTION_ID,
          dashboard_tab_id: TAB_3.id,
        }),
        createMockDashboardCard({
          id: -4,
          card_id: ORDERS_QUESTION_ID,
          dashboard_tab_id: TAB_4.id,
        }),
      ],
    }).then((dashboard) => H.visitDashboard(dashboard.id));

    // The o shortcut is registered by the header's bookmark toggle, and
    // visitDashboard only waits for the dashcard queries, so the keystroke can
    // land before that component has mounted and be dropped.
    H.dashboardHeader()
      .findByRole("button", { name: "Bookmark" })
      .should("be.visible");

    // The second press reads whether the dashboard is bookmarked from the
    // refetched bookmark list, so each toggle waits for its write to land and
    // for the sidebar to catch up before the next press.
    cy.realPress("o");
    cy.wait("@bookmarkDashboard");
    H.openNavigationSidebar();
    H.navigationSidebar()
      .findByRole("section", { name: "Bookmarks" })
      .should("contain.text", "Test Dashboard");

    cy.realPress("o");
    cy.wait("@unbookmarkDashboard");
    H.navigationSidebar()
      .findByRole("section", { name: "Bookmarks" })
      .should("not.exist");

    cy.realPress("e");
    cy.findByTestId("edit-bar").should(
      "contain.text",
      "You're editing this dashboard",
    );
    cy.realPress("f");
    cy.findByRole("menu", { name: /add a filter/i }).should("exist");
    cy.realPress("Escape");
    cy.realPress("e");
    cy.findByTestId("edit-bar").should("not.exist");

    cy.realPress("]");
    cy.findByRole("dialog", { name: "Info" }).should("exist");
    cy.realPress("]");
    cy.findByRole("dialog", { name: "Info" }).should("not.exist");

    cy.findByRole("tab", { name: "Tab 1" }).should(
      "have.attr",
      "aria-selected",
      "true",
    );
    cy.realPress("3");
    cy.findByRole("tab", { name: "Tab 3" }).should(
      "have.attr",
      "aria-selected",
      "true",
    );
    cy.realPress("1");
    cy.findByRole("tab", { name: "Tab 1" }).should(
      "have.attr",
      "aria-selected",
      "true",
    );
    // Doesn't error on pressing numbers out of bounds
    cy.realPress("7");
    cy.findByRole("tab", { name: "Tab 1" }).should(
      "have.attr",
      "aria-selected",
      "true",
    );
  });

  it("should support query builder shortcuts", () => {
    H.visitQuestion(ORDERS_BY_YEAR_QUESTION_ID);

    // This is a bit strange, but we need to focus something or pressing f
    // will open expand the spec list in cypress
    // Filter
    cy.findByTestId("filters-visibility-control").should("exist").focus();
    H.queryBuilderFiltersPanel().should("not.exist");
    cy.realPress("f");
    H.queryBuilderFiltersPanel().find(".ProseMirror").should("be.focused");
    H.blurFilterBar();

    // Summarize sidebar
    cy.realPress("s");
    H.summarySidebar().should("contain.text", "Summarize by");
    // the sidebar opens with its Summarize by field focused, which takes the keystrokes
    cy.focused()
      .should("have.attr", "aria-label", "Add a value by name")
      .blur();
    cy.realPress("s");
    H.summarySidebar().should("not.exist");

    // Sidesheet
    cy.realPress("]");
    cy.findByRole("dialog", { name: "Info" }).should("exist");
    cy.wait(REAL_PRESS_DELAY);
    cy.realPress("]");
    cy.findByRole("dialog", { name: "Info" }).should("not.exist");

    // Viz Settings
    cy.realPress("y");
    cy.findByTestId("chartsettings-sidebar").should("exist");
    cy.wait(REAL_PRESS_DELAY);
    cy.realPress("y");
    cy.findByTestId("chartsettings-sidebar").should("not.exist");

    // Viz toggle
    cy.findByTestId("visualization-root").should(
      "have.attr",
      "data-viz-ui-name",
      "Line",
    );
    cy.realPress("v");
    cy.findByTestId("visualization-root").should(
      "have.attr",
      "data-viz-ui-name",
      "Table",
    );

    // toggle notebook mode
    cy.findByTestId("step-data-0-0").should("not.exist");
    cy.realPress("e");
    cy.findByTestId("step-data-0-0").should("exist");
    cy.realPress("e");
    cy.findByTestId("step-data-0-0").should("not.exist");
    cy.findByTestId("visualization-root").should("exist");
  });
});
