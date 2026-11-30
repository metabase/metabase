const { H } = cy;
import { SAMPLE_DB_ID, USERS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import {
  ADMINISTRATORS_GROUP_ID,
  ADMIN_USER_ID,
  ALL_EXTERNAL_USERS_GROUP_ID,
  NORMAL_USER_ID,
} from "e2e/support/cypress_sample_instance_data";
import type {
  Collection,
  CollectionItem,
  CollectionPermissions,
  CollectionPermissionsGraph,
  User,
} from "metabase-types/api";
import { DataPermissionValue } from "metabase-types/api/permissions";

const { ORDERS_ID, PRODUCTS_ID } = SAMPLE_DATABASE;

const START_PREVIEW_PATH = "/api/ee/permission_debug/preview/session";
const END_PREVIEW_PATH = `${START_PREVIEW_PATH}/*`;
const READ_ONLY_TOAST =
  "This preview is read-only, so your change wasn't saved.";

const NORMAL_USER_NAME = H.getFullName(USERS.normal);

const TENANT = { name: "Gizmos", slug: "gizmo" };
const TENANT_USER = {
  first_name: "Gina",
  last_name: "Gizmo",
  email: "gina@gizmos.test",
};
const TENANT_USER_NAME = H.getFullName(TENANT_USER);

interface ActivityLogRow {
  topic: string;
  user_id: number;
  entity_type: string;
  entity_id: number;
}

describe("scenarios > admin > permissions > preview access", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.intercept("POST", START_PREVIEW_PATH).as("startPreview");
    cy.intercept("DELETE", END_PREVIEW_PATH).as("endPreview");
  });

  it("previews a user: shows what they can open, refuses what they can't and every write, and logs the start once", () => {
    createCountQuestion({
      name: "Orders visible to everyone",
      tableId: ORDERS_ID,
    }).then(({ body: allowedQuestion }) => {
      createAdminsOnlyQuestion("Orders for admins only").then(
        ({ body: blockedQuestion }) => {
          openPreviewAccessTab();

          cy.log("Nobody is picked yet");
          H.main()
            .findByText("Select a user or group to see what they can open")
            .should("be.visible");

          cy.findByRole("menuitem", { name: NORMAL_USER_NAME }).click();
          cy.wait("@startPreview")
            .its("response.body.token")
            .as("previewToken");
          cy.findByRole("status", { name: "Previewing as" })
            .should("contain", `Previewing as ${NORMAL_USER_NAME}`)
            .and("contain", "Read-only");
          H.main()
            .findByText(
              `Paste a question's link to see it as ${NORMAL_USER_NAME}`,
            )
            .should("be.visible");

          cy.log("A question the user can open renders as they see it");
          openInAddressBox(String(allowedQuestion.id));
          previewFrameBody(NORMAL_USER_NAME, allowedQuestion.id)
            .should("contain", "Orders visible to everyone")
            .and("contain", "18,760");

          cy.log("A question the user can't open shows the SDK's refusal");
          openInAddressBox(`/question/${blockedQuestion.id}`);
          previewFrameBody(NORMAL_USER_NAME, blockedQuestion.id)
            .findByTestId("sdk-error-container")
            .should("contain", "not found");
          previewFrameBody(NORMAL_USER_NAME, blockedQuestion.id).should(
            "not.contain",
            "Orders for admins only",
          );

          cy.log("A write from the frame is refused and says so");
          cy.intercept("POST", "/api/card").as("createCard");
          writeFromFrame(NORMAL_USER_NAME, blockedQuestion.id);
          cy.wait("@createCard").then(({ response }) => {
            expect(response?.statusCode).to.eq(403);
            expect(response?.body["error-code"]).to.eq("preview-read-only");
          });
          previewFrameBody(NORMAL_USER_NAME, blockedQuestion.id).should(
            "contain",
            READ_ONLY_TOAST,
          );

          assertOneStartRow(NORMAL_USER_ID);
          leavePreviewAccessTab();
        },
      );
    });
  });

  it("previews a tenant user, listed under their tenant", () => {
    createTenantUser().then(({ id: tenantUserId, sharedCollectionId }) => {
      createCountQuestion({
        name: "Products in the shared collection",
        tableId: PRODUCTS_ID,
        collectionId: sharedCollectionId,
      }).then(({ body: allowedQuestion }) => {
        createAdminsOnlyQuestion("Orders for admins only").then(
          ({ body: blockedQuestion }) => {
            openPreviewAccessTab();

            cy.log("Tenant users are listed under their tenant");
            H.main().findByText("Tenant users").should("be.visible");
            cy.findByRole("menuitem", { name: TENANT_USER_NAME })
              .should("contain", `${TENANT.name} · ${TENANT_USER.email}`)
              .click();
            cy.wait("@startPreview");

            cy.log("The band names the person, never the tenant");
            cy.findByRole("status", { name: "Previewing as" })
              .should("contain", `Previewing as ${TENANT_USER_NAME}`)
              .and("not.contain", TENANT.name);

            cy.log("A question the tenant user can open renders");
            openInAddressBox(String(allowedQuestion.id));
            previewFrameBody(TENANT_USER_NAME, allowedQuestion.id)
              .should("contain", "Products in the shared collection")
              .and("contain", "200");

            cy.log("A question they can't open shows the SDK's refusal");
            openInAddressBox(`/question/${blockedQuestion.id}`);
            previewFrameBody(TENANT_USER_NAME, blockedQuestion.id)
              .findByTestId("sdk-error-container")
              .should("contain", "not found");

            assertOneStartRow(tenantUserId);
            leavePreviewAccessTab();
          },
        );
      });
    });
  });
});

function createCountQuestion({
  name,
  tableId,
  collectionId = null,
}: {
  name: string;
  tableId: number;
  collectionId?: number | null;
}) {
  return H.createQuestion({
    name,
    display: "scalar",
    collection_id: collectionId,
    query: { "source-table": tableId, aggregation: [["count"]] },
  });
}

function createAdminsOnlyQuestion(name: string) {
  return H.createCollection({ name: "Admins only" }).then(
    ({ body: collection }) => {
      revokeCollectionFromEveryoneButAdmins(Number(collection.id));
      return createCountQuestion({
        name,
        tableId: ORDERS_ID,
        collectionId: Number(collection.id),
      });
    },
  );
}

// A new collection starts with the permissions of the root collection, and the
// default snapshot gives the "collection" group write access to the root.
function revokeCollectionFromEveryoneButAdmins(collectionId: number) {
  cy.request<CollectionPermissionsGraph>("GET", "/api/collection/graph").then(
    ({ body: { groups } }) => {
      const revoked: CollectionPermissions = {};
      Object.keys(groups)
        .filter((groupId) => Number(groupId) !== ADMINISTRATORS_GROUP_ID)
        .forEach((groupId) => {
          revoked[groupId] = { [collectionId]: "none" };
        });
      cy.updateCollectionGraph(revoked);
    },
  );
}

function createTenantUser() {
  H.updateSetting("use-tenants", true);
  cy.updatePermissionsGraph({
    [ALL_EXTERNAL_USERS_GROUP_ID!]: {
      [SAMPLE_DB_ID]: {
        "view-data": DataPermissionValue.UNRESTRICTED,
        "create-queries": DataPermissionValue.QUERY_BUILDER,
      },
    },
  });

  return H.createSharedTenantCollection("Shared with Gizmos").then(
    ({ body: sharedCollection }) =>
      cy
        .request<{ id: number }>("POST", "/api/ee/tenant", TENANT)
        .then(({ body: tenant }) =>
          cy.request<User>("POST", "/api/user", {
            ...TENANT_USER,
            tenant_id: tenant.id,
          }),
        )
        .then(({ body: user }) => ({
          id: Number(user.id),
          sharedCollectionId: Number(sharedCollection.id),
        })),
  );
}

function openPreviewAccessTab() {
  cy.visit("/admin/permissions");
  cy.findByRole("tab", { name: "Preview access" }).click();
}

// A preview's id is reused after each snapshot restore, so a preview still
// open at the end of a case could be ended by its request in the next case.
function leavePreviewAccessTab() {
  cy.findByRole("tab", { name: "Data" }).click();
  cy.wait("@endPreview").its("response.statusCode").should("eq", 204);
}

function openInAddressBox(text: string) {
  cy.findByLabelText("Address").clear().type(`${text}{enter}`);
}

function previewFrameBody(personName: string, questionId: number) {
  return cy
    .findByTitle(`What ${personName} sees`)
    .its("0.contentDocument")
    .should((document: Document) => {
      expect(document.location.pathname).to.contain(
        `/embed/permission-preview-content/question/${questionId}`,
      );
      expect(document.readyState).to.eq("complete");
    })
    .its("body")
    .then((body) => cy.wrap(body));
}

// Nothing in the frame writes, so the test sends the write itself, from the
// frame's own window with the preview's token, the way a request of the SDK would.
function writeFromFrame(personName: string, questionId: number) {
  previewFrameBody(personName, questionId);
  cy.get<string>("@previewToken").then((token) => {
    cy.findByTitle(`What ${personName} sees`)
      .its("0.contentWindow")
      .then((frameWindow: Window) => {
        frameWindow.fetch("/api/card", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-Metabase-Preview-Token": token,
          },
          body: JSON.stringify({ name: "Written in a preview" }),
        });
      });
  });
}

function assertOneStartRow(personId: number) {
  getActivityLogRows("permission-preview-start").then((rows) => {
    expect(rows).to.have.length(1);
    expect(rows[0].user_id).to.eq(ADMIN_USER_ID);
    expect(rows[0].entity_type).to.eq("user");
    expect(rows[0].entity_id).to.eq(personId);
  });
}

// The Activity log model of the Usage analytics collection.
function getActivityLogRows(topic: string) {
  return cy
    .request<Collection[]>("GET", "/api/collection")
    .then(({ body: collections }) => {
      const analytics = collections.find(
        ({ name }) => name === "Usage analytics",
      );
      return cy.request<{ data: CollectionItem[] }>(
        "GET",
        `/api/collection/${analytics?.id}/items`,
      );
    })
    .then(({ body }) => {
      const model = body.data.find(({ name }) => name === "Activity log");
      return cy.request<{
        data: { cols: { name: string }[]; rows: unknown[][] };
      }>("POST", `/api/card/${model?.id}/query`);
    })
    .then(({ body }) => {
      const { cols, rows } = body.data;
      // the app database decides the case of the column names: H2 upper, Postgres lower
      const names = cols.map(({ name }) => name.toLowerCase());
      const read = (row: unknown[], name: string) => row[names.indexOf(name)];

      return rows
        .map(
          (row): ActivityLogRow => ({
            topic: String(read(row, "topic")),
            user_id: Number(read(row, "user_id")),
            entity_type: String(read(row, "entity_type")),
            entity_id: Number(read(row, "entity_id")),
          }),
        )
        .filter((row) => row.topic === topic);
    });
}
