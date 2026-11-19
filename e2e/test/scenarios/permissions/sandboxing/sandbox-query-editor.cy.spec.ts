import { SAMPLE_DB_ID, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";

const { H } = cy;
const { PRODUCTS, PRODUCTS_ID } = SAMPLE_DATABASE;
const { ALL_USERS_GROUP, COLLECTION_GROUP } = USER_GROUPS;

const VIEW_DATA_PERMISSION_INDEX = 0;

type ProductRow = unknown[];

const createSandbox = (policyForm: object) => {
  cy.updatePermissionsGraph({
    [COLLECTION_GROUP]: {
      [SAMPLE_DB_ID]: {
        "view-data": { PUBLIC: { [PRODUCTS_ID]: "sandboxed" } },
        "create-queries": "query-builder",
      },
    },
  });
  cy.request("POST", "/api/mt/gtap", {
    group_id: COLLECTION_GROUP,
    table_id: PRODUCTS_ID,
    attribute_remappings: {},
    ...policyForm,
  });
};

const openSandboxFromGrid = () => {
  cy.visit(
    `/admin/permissions/data/group/${COLLECTION_GROUP}/database/${SAMPLE_DB_ID}`,
  );
  H.modifyPermission("Orders", VIEW_DATA_PERMISSION_INDEX, "Blocked");
  H.selectPermissionRow("Products", VIEW_DATA_PERMISSION_INDEX);
  H.popover().findByText("Edit row and column security").click();
};

const editQuery = () => {
  H.modal()
    .button(/Edit query/)
    .click();
  cy.findByRole("dialog", { name: "Sandbox query" }).should("be.visible");
  cy.findByTestId("admin-navbar").should("be.visible");
};

const finishEditing = () => {
  cy.findByRole("dialog", { name: "Sandbox query" }).button("Done").click();
  cy.findByRole("dialog", { name: "Sandbox query" }).should("not.exist");
  H.assertPermissionForItem("Orders", VIEW_DATA_PERMISSION_INDEX, "Blocked");
  H.savePermissions();
};

const openNewSandboxModal = () => {
  cy.updatePermissionsGraph({
    [COLLECTION_GROUP]: {
      [SAMPLE_DB_ID]: {
        "view-data": { PUBLIC: { [PRODUCTS_ID]: "unrestricted" } },
        "create-queries": "query-builder",
      },
    },
  });
  cy.visit(
    `/admin/permissions/data/group/${COLLECTION_GROUP}/database/${SAMPLE_DB_ID}`,
  );
  H.modifyPermission(
    "Products",
    VIEW_DATA_PERMISSION_INDEX,
    "Row and column security",
  );
  H.modal()
    .findByRole("radio", {
      name: "Use a saved question to create a custom view for this table",
    })
    .click();
};

const chooseNewQueryEntry = (entry: string) => {
  H.modal()
    .button(/New query/)
    .click();
  cy.findByRole("menuitem", { name: new RegExp(entry) }).click();
};

const startNewSandboxQuery = (entry: string) => {
  openNewSandboxModal();
  chooseNewQueryEntry(entry);
  cy.findByRole("dialog", { name: "Sandbox query" }).should("be.visible");
};

const SNIPPET_TAG = "snippet: sandbox category";

const createNativeQuestionWithSnippet = () => {
  cy.request("POST", "/api/native-query-snippet", {
    name: "sandbox category",
    content: "CATEGORY = 'Gizmo'",
  }).then(({ body: { id: snippetId } }: { body: { id: number } }) => {
    cy.wrap(snippetId).as("snippetId");
    H.createNativeQuestion({
      name: "Gizmo products",
      native: {
        query: `SELECT * FROM PRODUCTS WHERE {{${SNIPPET_TAG}}}`,
        "template-tags": {
          [SNIPPET_TAG]: {
            id: "e2e-snippet-tag",
            name: SNIPPET_TAG,
            "display-name": SNIPPET_TAG,
            type: "snippet",
            "snippet-name": "sandbox category",
            "snippet-id": snippetId,
          },
        },
      },
    });
  });
};

const sandboxedProductRows = () => {
  cy.signIn("normal");
  return cy
    .request("POST", "/api/dataset", {
      database: SAMPLE_DB_ID,
      type: "query",
      query: { "source-table": PRODUCTS_ID },
    })
    .then(
      ({ body }: { body: { data: { rows: ProductRow[] } } }) => body.data.rows,
    );
};

describe("admin > permissions > sandboxing > sandbox query editor", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.blockUserGroupPermissions(ALL_USERS_GROUP);
  });

  it("edits an MBQL sandbox query and stores it on Save changes", () => {
    createSandbox({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "query",
        query: {
          "source-table": PRODUCTS_ID,
          filter: ["=", ["field", PRODUCTS.CATEGORY, null], "Gizmo"],
        },
      },
    });

    openSandboxFromGrid();
    H.modal().findByTestId("sandbox-query-notebook").should("be.visible");
    editQuery();

    cy.findByRole("dialog", { name: "Sandbox query" }).within(() => {
      cy.button("Row limit").click();
      cy.findByPlaceholderText("Enter a limit").type("3").blur();
      cy.findByTestId("mapping-editor").should("be.visible");
    });
    finishEditing();

    sandboxedProductRows().then((rows) => {
      expect(rows).to.have.length(3);
      rows.forEach((row) => expect(row[3]).to.eq("Gizmo"));
    });
  });

  it("edits a native sandbox query without snippets and stores it on Save changes", () => {
    createSandbox({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "native",
        native: { query: "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Gizmo'" },
      },
    });

    openSandboxFromGrid();
    H.modal()
      .findByTestId("sandbox-query-sql")
      .should("contain.text", "CATEGORY = 'Gizmo'");
    editQuery();

    cy.findByRole("dialog", { name: "Sandbox query" }).within(() => {
      cy.findByLabelText("SQL Snippets").should("not.exist");
      cy.findByLabelText("Variables").should("exist");
    });
    H.NativeEditor.clear().type(
      "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Widget'",
    );
    finishEditing();

    sandboxedProductRows().then((rows) => {
      expect(rows.length).to.be.greaterThan(0);
      rows.forEach((row) => expect(row[3]).to.eq("Widget"));
    });
  });

  it("shows a query over a native question as compiled SQL that cannot be edited", () => {
    H.createNativeQuestion(
      {
        name: "Native products",
        native: { query: "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Gizmo'" },
      },
      { loadMetadata: true, wrapId: true, idAlias: "nativeQuestionId" },
    );
    cy.get<number>("@nativeQuestionId").then((nativeQuestionId) => {
      H.createQuestion(
        {
          name: "Products on native products",
          query: { "source-table": `card__${nativeQuestionId}`, limit: 1000 },
        },
        { loadMetadata: true, wrapId: true, idAlias: "questionId" },
      );
    });
    cy.signInAsAdmin();
    cy.get<number>("@questionId").then((questionId) =>
      createSandbox({ source_question_id: questionId }),
    );

    cy.visit(
      `/admin/permissions/data/group/${COLLECTION_GROUP}/database/${SAMPLE_DB_ID}`,
    );
    H.selectPermissionRow("Products", VIEW_DATA_PERMISSION_INDEX);
    H.popover().findByText("Edit row and column security").click();

    H.modal().within(() => {
      cy.findByTestId("sandbox-query-compiled-sql")
        .should("contain.text", "CATEGORY = 'Gizmo'")
        .and("contain.text", "LIMIT");
      cy.button(/Edit query/).should("be.disabled");
      cy.findByText(
        "This query builds on a native query, so it can’t be edited. Replace it with a new query instead.",
      ).should("be.visible");
    });
  });

  it("creates a sandbox from a new notebook query, which starts on the sandboxed table", () => {
    startNewSandboxQuery("Use the notebook editor");

    cy.findByRole("dialog", { name: "Sandbox query" }).within(() => {
      cy.findByTestId("step-data-0-0").should("contain.text", "Products");
      cy.button("Row limit").click();
      cy.findByPlaceholderText("Enter a limit").type("3").blur();
    });
    cy.findByRole("dialog", { name: "Sandbox query" }).button("Done").click();
    cy.findByRole("dialog", { name: "Sandbox query" }).should("not.exist");
    H.assertPermissionForItem(
      "Products",
      VIEW_DATA_PERMISSION_INDEX,
      "Row and column security",
    );
    H.savePermissions();

    sandboxedProductRows().then((rows) => expect(rows).to.have.length(3));
  });

  it("creates a sandbox from a new native query", () => {
    startNewSandboxQuery("Use a native query");

    H.NativeEditor.type("SELECT * FROM PRODUCTS WHERE CATEGORY = 'Widget'");
    cy.findByRole("dialog", { name: "Sandbox query" }).button("Done").click();
    cy.findByRole("dialog", { name: "Sandbox query" }).should("not.exist");
    H.savePermissions();

    sandboxedProductRows().then((rows) => {
      expect(rows.length).to.be.greaterThan(0);
      rows.forEach((row) => expect(row[3]).to.eq("Widget"));
    });
  });

  it("copies a question's closed query into a sandbox, unaffected by later edits to its snippet", () => {
    createNativeQuestionWithSnippet();
    openNewSandboxModal();
    chooseNewQueryEntry("Copy a query from an existing question");

    H.entityPickerModal().within(() => {
      cy.findByText("Copy a query from a question").should("be.visible");
      cy.findByText("Our analytics").click();
      cy.findByText("Gizmo products").click();
      cy.button("Copy query").click();
    });
    H.modal()
      .findByTestId("sandbox-query-sql")
      .should("contain.text", "WHERE CATEGORY = 'Gizmo'")
      .and("not.contain.text", "snippet");

    cy.get<number>("@snippetId").then((snippetId) =>
      cy.request("PUT", `/api/native-query-snippet/${snippetId}`, {
        content: "CATEGORY = 'Widget'",
      }),
    );
    H.modal().button("Save").click();
    H.savePermissions();

    sandboxedProductRows().then((rows) => {
      expect(rows.length).to.be.greaterThan(0);
      rows.forEach((row) => expect(row[3]).to.eq("Gizmo"));
    });
  });

  it("repairs a failed-conversion sandbox from its old question's query and stores it on Save changes", () => {
    // A failed conversion only happens at startup, so the sandbox reads are stubbed to show one.
    createSandbox({
      dataset_query: {
        database: SAMPLE_DB_ID,
        type: "native",
        native: { query: "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Widget'" },
      },
    });
    H.createNativeQuestion({
      name: "Gizmo products",
      native: { query: "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Gizmo'" },
    }).then(({ body: question }) => {
      cy.intercept("GET", "/api/mt/gtap?*", (request) => {
        request.continue((response) => {
          response.body = {
            ...response.body,
            conversion_state: "failed",
            dataset_query: null,
          };
        });
      });
      cy.intercept("GET", "/api/mt/gtap/*/failure", {
        status: "refused",
        message: "Cannot close the query: the snippet “gone” does not exist.",
        source_question: {
          id: question.id,
          name: question.name,
          dataset_query: question.dataset_query,
        },
      });
    });

    openSandboxFromGrid();
    H.modal()
      .findByRole("alert", { name: "collection can’t see Products" })
      .within(() => {
        cy.findByText(/“Gizmo products”, can’t be used as a sandbox query/);
        cy.button("Fix the old query").click();
      });
    cy.findByRole("dialog", { name: "Sandbox query" }).should("be.visible");
    H.NativeEditor.get().should("contain.text", "CATEGORY = 'Gizmo'");
    finishEditing();

    sandboxedProductRows().then((rows) => {
      expect(rows.length).to.be.greaterThan(0);
      rows.forEach((row) => expect(row[3]).to.eq("Gizmo"));
    });
  });
});
