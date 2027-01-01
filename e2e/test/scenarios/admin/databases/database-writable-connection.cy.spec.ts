import { WRITABLE_DB_CONFIG, WRITABLE_DB_ID } from "e2e/support/cypress_data";
import { FIRST_COLLECTION_ID } from "e2e/support/cypress_sample_instance_data";
import type {
  CardId,
  DatabaseId,
  ModelCacheState,
  TransformTagId,
} from "metabase-types/api";

const { H } = cy;

type DatabaseCredentials = {
  username: string;
  password: string;
};

const DEFAULT_USER: DatabaseCredentials = {
  username: WRITABLE_DB_CONFIG.mysql.connection.user,
  password: WRITABLE_DB_CONFIG.mysql.connection.password,
};

const READ_ONLY_USER: DatabaseCredentials = {
  username: "readonly_user",
  password: "readonly_user",
};

const SHA256_USER: DatabaseCredentials = {
  username: "sha256_user",
  password: "sha256_user",
};

const DATABASE_NAME = WRITABLE_DB_CONFIG.mysql.connection.database;
const TRANSFORM_TABLE_NAME = "transform_table";

const ORDERS_TABLE_NAME = "ORDERS";

describe("scenarios > admin > databases > writable connection", () => {
  beforeEach(() => {
    H.restore("mysql-writable");
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.updateSetting("transforms-enabled", true);
    createUser(READ_ONLY_USER);
    setupTableData();
  });

  afterEach(() => {
    dropUser(READ_ONLY_USER);
    dropUser(SHA256_USER);
    dropTable(ORDERS_TABLE_NAME);
    dropTable(TRANSFORM_TABLE_NAME);
  });

  it("should validate, create, and edit a writable connection and show the health of each connection", () => {
    visitDatabase(WRITABLE_DB_ID);
    getWritableConnectionInfoSection()
      .findByText("Add writable connection")
      .click();

    cy.log("should validate writable connection details on save");
    fillInCredentials({
      username: "invalid",
      password: "invalid",
    });
    cy.button("Save").click();
    cy.findByRole("alert").should(
      "contain.text",
      "Metabase tried, but couldn't connect",
    );

    cy.log("should create and edit a writable connection");
    fillInCredentials(DEFAULT_USER);
    // The submit button reads "Failed" for 5 s after the rejected save
    cy.button("Save", 10_000).click();
    getWritableConnectionInfoSection().should("be.visible");
    updateWritableConnection(READ_ONLY_USER);

    cy.log("should show the health of each connection");
    getMainConnectionInfoSection().within(() => {
      getDatabaseConnectionHealthInfo().should("have.text", "Connected");
    });
    getWritableConnectionInfoSection().within(() => {
      getDatabaseConnectionHealthInfo().should("have.text", "Connected");
    });

    dropUser(READ_ONLY_USER);
    visitDatabase(WRITABLE_DB_ID);
    getMainConnectionInfoSection().within(() => {
      getDatabaseConnectionHealthInfo().should("have.text", "Connected");
    });
    getWritableConnectionInfoSection().within(() => {
      // MySQL picks a login method for a user that doesn't exist, so the error is that method's: the login is denied, the
      // server doesn't have the method, or the client doesn't have the server's public key
      getDatabaseConnectionHealthInfo()
        .invoke("text")
        .should(
          "match",
          /Access denied for user|Plugin .* is not loaded|RSA public key is not available/,
        );
    });
  });

  // Only the uberjar has the client plugin for this login method, so no backend test can cover the login itself
  it("should connect as a user that logs in with sha256_password", () => {
    createUser(SHA256_USER, "WITH sha256_password");

    visitDatabase(WRITABLE_DB_ID);
    updateMainConnection(SHA256_USER);
    getMainConnectionInfoSection().within(() => {
      getDatabaseConnectionHealthInfo().should("have.text", "Connected");
    });
  });

  it("should be able to run transforms with a writable connection", () => {
    visitDatabase(WRITABLE_DB_ID);

    createTransform().then(({ body: transform }) => {
      updateMainConnection(READ_ONLY_USER);
      H.runTransformAndWaitForFailure(transform.id);

      createWritableConnection(DEFAULT_USER);
      H.runTransformAndWaitForSuccess(transform.id);
    });
  });

  it("should be able to run transforms via a job with a writable connection", () => {
    visitDatabase(WRITABLE_DB_ID);
    updateMainConnection(READ_ONLY_USER);
    createWritableConnection(DEFAULT_USER);

    H.createTransformTag({ name: "New tag" }).then(({ body: tag }) => {
      createTransform({ tagIds: [tag.id] });
      H.createTransformJob({
        schedule: "* * * * * ? *", // every second
        tag_ids: [tag.id],
      });
    });
    H.waitForSucceededTransformRuns();
  });

  it("should be able to use model actions with a writable connection", () => {
    visitDatabase(WRITABLE_DB_ID);

    cy.log("Data actions should be enabled for this db");
    cy.findByLabelText("Data actions").should("be.checked");

    createModelWithAction().then((action) => {
      updateMainConnection(READ_ONLY_USER);
      runAction(action.id).then(expectFailure);

      createWritableConnection(DEFAULT_USER);
      runAction(action.id).then(expectSuccess);
    });
  });

  it("should be able to use model persistence with a writable connection", () => {
    enableGlobalModelPersistence();

    visitDatabase(WRITABLE_DB_ID);
    enableModelPersistence();

    createModel().then((model) => {
      enablePersistenceForModel(model.id);

      updateMainConnection(READ_ONLY_USER);
      refreshModelPersistenceAndAwaitError(model.id);

      createWritableConnection(DEFAULT_USER);
      refreshModelPersistenceAndAwaitSuccess(model.id);

      cy.visit(`/model/${model.id}`);
      H.openQuestionActions("Edit settings");
      cy.findByLabelText("Persist model data").should("be.checked");
    });
  });

  it("should be able to use table editing with a writable connection", () => {
    visitDatabase(WRITABLE_DB_ID);
    enableTableEditing();

    updateMainConnection(READ_ONLY_USER);
    performTableEdit().then(expectFailure);

    createWritableConnection(DEFAULT_USER);
    performTableEdit().then(expectSuccess);
  });

  it("should be possible to use uploads with a writable connection", () => {
    H.enableUploads("mysql");
    visitDatabase(WRITABLE_DB_ID);

    updateMainConnection(READ_ONLY_USER);
    performUpload().then(expectFailure);

    createWritableConnection(DEFAULT_USER);
    performUpload().then(expectSuccess);
  });
});

function createTransform({ tagIds = [] }: { tagIds?: TransformTagId[] } = {}) {
  return H.createTransform({
    name: "Test transform",
    source: {
      type: "query",
      query: {
        database: WRITABLE_DB_ID,
        type: "native",
        native: {
          query: `SELECT * FROM ${ORDERS_TABLE_NAME} LIMIT 5`,
        },
      },
    },
    target: {
      type: "table",
      database: WRITABLE_DB_ID,
      name: TRANSFORM_TABLE_NAME,
      schema: null,
    },
    tag_ids: tagIds,
  });
}

function queryDB(query: string) {
  return H.queryWritableDB(query, "mysql");
}

function createUser(credentials: DatabaseCredentials, authMethod = "") {
  queryDB(
    `CREATE USER IF NOT EXISTS ${credentials.username} IDENTIFIED ${authMethod} BY '${credentials.password}';
     GRANT SELECT ON ${DATABASE_NAME}.* TO '${credentials.username}';  `,
  );
}

function dropUser(credentials: DatabaseCredentials) {
  queryDB(`DROP USER IF EXISTS '${credentials.username}';`);
}

function dropTable(tableName: string) {
  queryDB(`DROP TABLE IF EXISTS ${tableName};`);
}

function setupTableData() {
  queryDB(`
    CREATE TABLE IF NOT EXISTS ${ORDERS_TABLE_NAME} (id INT, name VARCHAR(255));
    INSERT INTO ${ORDERS_TABLE_NAME} VALUES (1, 'Row 1'), (2, 'Row 2'), (3, 'Row 3');
  `).then(() => H.resyncDatabase({ dbId: WRITABLE_DB_ID }));
}

function visitDatabase(databaseId: DatabaseId) {
  cy.visit(`/admin/databases/${databaseId}`);
}

function getMainConnectionInfoSection() {
  return cy.findByTestId("database-connection-info-section");
}

function getWritableConnectionInfoSection() {
  return cy.findByTestId("writable-connection-info-section");
}

function getDatabaseConnectionHealthInfo() {
  return cy.findByTestId("database-connection-health-info");
}

function fillInCredentials(credentials: DatabaseCredentials) {
  cy.findByLabelText("Username").clear().type(credentials.username);
  cy.findByLabelText("Password").clear().type(credentials.password);
}

function createWritableConnection(credentials: DatabaseCredentials) {
  getWritableConnectionInfoSection()
    .findByText("Add writable connection")
    .click();
  fillInCredentials(credentials);
  cy.button("Save").click();
  getWritableConnectionInfoSection().should("be.visible");
}

function updateMainConnection(credentials: DatabaseCredentials) {
  getMainConnectionInfoSection().findByText("Edit connection details").click();
  fillInCredentials(credentials);
  cy.button("Save changes").click();
  getMainConnectionInfoSection().should("be.visible");
}

function updateWritableConnection(credentials: DatabaseCredentials) {
  getWritableConnectionInfoSection()
    .findByText("Edit connection details")
    .click();
  fillInCredentials(credentials);
  cy.button("Save changes").click();
  getWritableConnectionInfoSection().should("be.visible");
}

function createModel() {
  return H.createTestNativeQuery({
    database: WRITABLE_DB_ID,
    query: `SELECT * FROM ${ORDERS_TABLE_NAME}`,
  }).then((dataset_query) =>
    H.createCard({
      name: "Test model",
      type: "model",
      dataset_query,
    }),
  );
}

function createModelWithAction() {
  return createModel().then((model) =>
    H.createAction({
      type: "query",
      name: "Delete row",
      model_id: model.id,
      parameters: [],
      dataset_query: {
        database: WRITABLE_DB_ID,
        type: "native",
        native: {
          query: `DELETE FROM ${ORDERS_TABLE_NAME} WHERE id = 1`,
        },
      },
    }),
  );
}

function runAction(actionId: number) {
  return cy.request({
    failOnStatusCode: false,
    method: "POST",
    url: `/api/action/${actionId}/execute`,
    body: JSON.stringify({
      parameters: {},
    }),
  });
}

function expectFailure(response: Cypress.Response<unknown>) {
  expect(response.status).to.be.gte(400);
}

function expectSuccess(response: Cypress.Response<unknown>) {
  expect(response.status).to.be.lt(400);
}

function enableTableEditing() {
  cy.findByLabelText("Editable tables").scrollIntoView().click({ force: true });
}

function performTableEdit() {
  return H.getTableId({
    databaseId: WRITABLE_DB_ID,
    name: ORDERS_TABLE_NAME,
  }).then((tableId) =>
    cy.request({
      failOnStatusCode: false,
      method: "POST",
      url: "/api/ee/action-v2/execute-bulk",
      headers: {
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        action: "data-grid.row/create",
        scope: { "table-id": tableId },
        inputs: [{ ID: 42 }],
      }),
    }),
  );
}

function enableGlobalModelPersistence() {
  cy.visit("/admin/performance/models");
  cy.intercept("POST", "/api/persist/enable").as("enableGlobalPersistence");
  cy.findByLabelText("Disabled").click({ force: true });
  // Wait for the global setting to land before navigating away — otherwise the
  // database page can boot from a stale `persisted-models-enabled` and never
  // render the per-database "Model persistence" toggle.
  cy.wait("@enableGlobalPersistence");
}

function enableModelPersistence() {
  cy.intercept("POST", "/api/persist/database/*/persist").as(
    "enableDbPersistence",
  );
  cy.findByLabelText("Model persistence").click({ force: true });
  // Wait for the database-level persist setting to be saved before persisting a
  // model — the persist endpoint returns 400 ("Persisting models not enabled
  // for database") if the card is persisted before this request lands.
  cy.wait("@enableDbPersistence");
}

function enablePersistenceForModel(modelId: CardId) {
  return cy.request("POST", `/api/persist/card/${modelId}/persist`, {
    headers: {
      "Content-Type": "application/json",
    },
    body: "{}",
  });
}

function refreshModelPersistence(modelId: CardId) {
  return cy.request("POST", `/api/persist/card/${modelId}/refresh`);
}

export function refreshModelPersistenceAndAwaitStatus(
  modelId: CardId,
  state: ModelCacheState,
) {
  return refreshModelPersistence(modelId).then(() => {
    H.retryRequest(
      () => cy.request(`/api/persist/card/${modelId}`),
      (response) => response.status === 200 && response.body.state === state,
    );
  });
}

function refreshModelPersistenceAndAwaitError(modelId: CardId) {
  return refreshModelPersistenceAndAwaitStatus(modelId, "error");
}

function refreshModelPersistenceAndAwaitSuccess(modelId: CardId) {
  return refreshModelPersistenceAndAwaitStatus(modelId, "persisted");
}

function performUpload() {
  const file = H.VALID_CSV_FILES[0];
  return cy
    .fixture(`${H.FIXTURE_PATH}/${file.fileName}`)
    .then((file) => Cypress.Blob.binaryStringToBlob(file))
    .then((blob) => {
      const formData = new FormData();
      formData.append("file", blob, file.fileName);
      formData.append("collection_id", FIRST_COLLECTION_ID.toString());

      return cy.request({
        url: "/api/upload/csv",
        method: "POST",
        failOnStatusCode: false,
        headers: {
          "content-type": "multipart/form-data",
        },
        body: formData,
      });
    });
}
