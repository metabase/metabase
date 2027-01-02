const { H } = cy;
import { SAMPLE_DB_ID, USERS, USER_GROUPS } from "e2e/support/cypress_data";
import { SAMPLE_DATABASE } from "e2e/support/cypress_sample_database";
import { ADMINISTRATORS_GROUP_ID } from "e2e/support/cypress_sample_instance_data";
import type {
  CollectionPermissions,
  CollectionPermissionsGraph,
} from "metabase-types/api";

const { ORDERS, ORDERS_ID, PEOPLE, PEOPLE_ID } = SAMPLE_DATABASE;
const { ALL_USERS_GROUP, COLLECTION_GROUP, DATA_GROUP } = USER_GROUPS;

const START_PREVIEW_PATH = "/api/ee/permission_debug/preview/session";
const END_PREVIEW_PATH = `${START_PREVIEW_PATH}/*`;
const TOKEN_HEADER = "x-metabase-preview-token";

const NORMAL_USER_NAME = H.getFullName(USERS.normal);
const SANDBOXED_USER_NAME = H.getFullName(USERS.sandboxed);

describe("scenarios > admin > permissions > preview access", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");

    cy.intercept("POST", START_PREVIEW_PATH).as("startPreview");
    cy.intercept("DELETE", END_PREVIEW_PATH).as("endPreview");
  });

  it("previews a user: shows what they can open, and refuses what they can't open or change", () => {
    H.createCollection({ name: "Shared reports" }).then(({ body }) => {
      createCountQuestion({
        name: "Orders visible to everyone",
        collectionId: Number(body.id),
      }).then(({ body: question }) => {
        cy.wrap(question.id).as("questionId");
      });
      H.createDashboardWithQuestions({
        dashboardDetails: {
          name: "Sales overview",
          collection_id: Number(body.id),
        },
        questions: [
          {
            name: "Orders on the dashboard",
            display: "scalar",
            query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
          },
        ],
      }).then(({ dashboard }) => cy.wrap(dashboard.id).as("dashboardId"));
    });
    createAdminsOnlyQuestion("Orders for admins only").then(({ body }) =>
      cy.wrap(body.id).as("blockedQuestionId"),
    );
    cy.intercept("GET", "/api/card/*").as("getCard");

    openPreviewAccessTab();

    cy.log("Nobody is picked yet");
    H.main()
      .findByText("Select a user or group to see what they can open")
      .should("be.visible");

    cy.findByRole("button", { name: NORMAL_USER_NAME }).click();
    cy.wait("@startPreview").its("response.body.token").as("token");
    cy.findByRole("status", { name: "Previewing as" })
      .should("contain", `Previewing as ${NORMAL_USER_NAME}`)
      .and("contain", "Read-only");

    cy.log("The address box follows the person's way through the frame");
    previewFrameBody("collection/all").findByText("Our analytics").click();
    previewFrameBody("collection/all").findByText("Shared reports").click();
    cy.findByLabelText("Address")
      .invoke("val")
      .should("match", /^\/collection\/\d+$/);

    previewFrameBody("collection/all").findByText("Sales overview").click();
    previewFrameBody("collection/all").should("contain", "18,760");
    cy.get("@dashboardId").then((id) =>
      cy.findByLabelText("Address").should("have.value", `/dashboard/${id}`),
    );

    previewFrameBody("collection/all")
      .findByRole("button", { name: /Back to collections$/ })
      .click();
    previewFrameBody("collection/all")
      .findByText("Orders visible to everyone")
      .click();
    previewFrameBody("collection/all").should("contain", "18,760");

    cy.log("The frame's requests carry the preview token and no cookie");
    cy.wait("@getCard")
      .its("request.headers")
      .should("have.property", TOKEN_HEADER);
    cy.get("@getCard")
      .its("request.headers")
      .should("not.have.property", "cookie");

    cy.log("A question the user can't open shows the SDK's refusal");
    cy.get("@blockedQuestionId").then((id) => {
      openInAddressBox(`/question/${id}`);
      previewFrameBody(`question/${id}`)
        .findByTestId("sdk-error-container")
        .should("contain", "not found");
      previewFrameBody(`question/${id}`).should(
        "not.contain",
        "Orders for admins only",
      );
    });

    cy.log("An item that doesn't exist shows Metabase's not found page");
    openInAddressBox("/dashboard/999999");
    previewFrameBody("dashboard/999999")
      .findByText("We're a little lost...")
      .should("be.visible");

    cy.log("A write is refused, and the frame says so");
    cy.get<number>("@questionId").then((id) => {
      cy.get<string>("@token").then((token) => {
        previewFrameWindow()
          .then((frameWindow) =>
            frameWindow.fetch(`/api/bookmark/card/${id}`, {
              method: "POST",
              headers: { [TOKEN_HEADER]: token },
            }),
          )
          .its("status")
          .should("eq", 403);
      });
    });
    previewFrameBody("dashboard/999999")
      .findByText("This preview is read-only, so your change wasn't saved.")
      .should("be.visible");

    leavePreviewAccessTab();
  });

  it("explains a dashboard with a blocked card and shows why its table is blocked", () => {
    const blockPeople = {
      [SAMPLE_DB_ID]: {
        "view-data": {
          PUBLIC: { [ORDERS_ID]: "unrestricted", [PEOPLE_ID]: "blocked" },
        },
      },
    } as const;
    cy.updatePermissionsGraph({
      [ALL_USERS_GROUP]: blockPeople,
      [COLLECTION_GROUP]: blockPeople,
      [DATA_GROUP]: blockPeople,
    });
    H.createDashboardWithQuestions({
      dashboardDetails: { name: "Customers and orders" },
      questions: [
        {
          name: "Orders count",
          display: "scalar",
          query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
        },
        {
          name: "People count",
          display: "scalar",
          query: { "source-table": PEOPLE_ID, aggregation: [["count"]] },
        },
      ],
    }).then(({ dashboard }) => cy.wrap(dashboard.id).as("dashboardId"));

    openPreviewAccessTab();
    cy.findByRole("button", { name: NORMAL_USER_NAME }).click();
    cy.wait("@startPreview");
    cy.get("@dashboardId").then((id) => openInAddressBox(`/dashboard/${id}`));
    cy.findByRole("button", { name: "Explain access" }).click();

    const verdict = `${NORMAL_USER_NAME} can open this dashboard but can't see 1 of its 2 cards.`;
    cy.findByRole("complementary", { name: "Explain access" }).within(() => {
      cy.findByText(verdict).should("be.visible");
      cy.findByRole("button", { name: "People: Blocked" }).click();

      cy.findByText(
        `${NORMAL_USER_NAME} is blocked from Sample Database / People.`,
      ).should("be.visible");
      cy.findByRole("button", { name: /Back$/ }).click();
      cy.findByText(verdict).should("be.visible");
    });

    leavePreviewAccessTab();
  });

  it("previews a group, filters rows by the picked attribute value, and explains the question", () => {
    H.blockUserGroupPermissions(ALL_USERS_GROUP);
    cy.sandboxTable({
      table_id: ORDERS_ID,
      group_id: COLLECTION_GROUP,
      attribute_remappings: {
        user_id: ["dimension", ["field", ORDERS.USER_ID, null]],
      },
    });
    cy.sandboxTable({
      table_id: PEOPLE_ID,
      group_id: COLLECTION_GROUP,
      attribute_remappings: {
        state: ["dimension", ["field", PEOPLE.STATE, null]],
      },
    });
    H.createCollection({ name: "Shared reports" }).then(({ body }) => {
      createCountQuestion({
        name: "Orders of one customer",
        collectionId: Number(body.id),
      }).then(({ body: question }) => cy.wrap(question.id).as("questionId"));
    });

    openPreviewAccessTab();
    cy.findByRole("tab", { name: "Groups" }).click();
    cy.findByRole("button", { name: "collection" }).click();
    cy.wait("@startPreview")
      .its("request.body")
      .should("not.have.property", "attributes");
    cy.findByRole("status", { name: "Previewing as" }).should(
      "contain",
      "Previewing as a member of collection",
    );

    cy.findByRole("button", { name: "state: No value" }).should("be.visible");

    cy.get("@questionId").then((id) => openInAddressBox(`/question/${id}`));

    cy.log("Every chip of the group stays, whatever item is open");
    cy.findByRole("button", { name: "state: No value" }).should("be.visible");
    cy.findByRole("button", { name: "Explain access" }).click();
    cy.findByRole("complementary", { name: "Explain access" }).within(() => {
      cy.log(
        "Preparing the query fails with no value, and the rules still show",
      );
      // The sentence's last character sits in a span with the info icon
      cy.contains(
        "Can't tell if a member of collection can see this question.",
      ).should("be.visible");
      cy.findByText("Row and column security").should("be.visible");
      cy.findByText("user_id:").should("be.visible");
      cy.findByText("No value").should("be.visible");
      cy.findByText("→ Orders.User ID").should("be.visible");
      cy.findByText("Rules set by collection").should("be.visible");
    });

    cy.findByRole("button", { name: "user_id: No value" }).click();
    cy.findByRole("textbox", { name: "user_id" }).type("1{enter}");

    cy.wait("@startPreview")
      .its("request.body.attributes")
      .should("deep.equal", { user_id: "1" });
    cy.findByRole("button", { name: "user_id: 1" }).should("be.visible");
    cy.get("@questionId").then((id) => {
      previewFrameBody(`question/${id}`, "collection")
        .findByTestId("scalar-value")
        .should("have.text", "11");
    });
    cy.findByRole("complementary", { name: "Explain access" }).within(() => {
      cy.findByText("A member of collection can see this question.").should(
        "be.visible",
      );
      cy.findByText("as a member of collection").should("be.visible");
      cy.findByText("Row and column security").should("be.visible");
    });

    leavePreviewAccessTab();
  });

  it("starts a new preview when the browser's Back button returns to the page", () => {
    openPreviewAccessTab();
    cy.findByRole("tab", { name: "Groups" }).click();
    cy.findByRole("button", { name: "collection" }).click();
    cy.wait("@startPreview");
    previewFrameBody("collection/all", "collection")
      .findByText("Our analytics")
      .should("be.visible");

    cy.log("Leaving for another site ends the preview");
    // A page of Metabase would ask for the current user again, and hide the bug
    cy.intercept("GET", "/another-site", {
      headers: { "content-type": "text/html" },
      body: "<h1>Another site</h1>",
    });
    cy.visit("/another-site");
    cy.findByRole("heading", { name: "Another site" }).should("be.visible");
    cy.wait("@endPreview").its("response.statusCode").should("eq", 204);

    cy.log("The admin is still an admin after going back");
    cy.go("back");
    cy.wait("@startPreview").its("response.statusCode").should("eq", 200);
    cy.findByRole("status", { name: "Previewing as" }).should(
      "contain",
      "Previewing as a member of collection",
    );
    previewFrameBody("collection/all", "collection")
      .findByText("Our analytics")
      .should("be.visible");

    leavePreviewAccessTab();
  });

  it("explains a question that row and column security filters for the user", () => {
    H.blockUserGroupPermissions(ALL_USERS_GROUP);
    cy.sandboxTable({
      table_id: ORDERS_ID,
      attribute_remappings: {
        attr_uid: ["dimension", ["field", ORDERS.USER_ID, null]],
      },
    });
    createCountQuestion({ name: "My orders" }).then(({ body }) =>
      cy.wrap(body.id).as("questionId"),
    );

    openPreviewAccessTab();
    cy.findByRole("button", { name: SANDBOXED_USER_NAME }).click();
    cy.wait("@startPreview");

    cy.get("@questionId").then((id) => {
      openInAddressBox(`/question/${id}`);
      previewFrameBody(`question/${id}`, SANDBOXED_USER_NAME)
        .findByTestId("scalar-value")
        .should("have.text", "11");
    });
    cy.findByRole("button", { name: "Explain access" }).click();

    cy.findByRole("complementary", { name: "Explain access" }).within(() => {
      cy.findByText(`${SANDBOXED_USER_NAME} can see this question.`).should(
        "be.visible",
      );
      cy.findByText("Row and column security").should("be.visible");
      cy.findByText("attr_uid:").should("be.visible");
      cy.findByText("→ Orders.User ID").should("be.visible");
      cy.findByText("Rules set by collection").should("be.visible");
    });

    leavePreviewAccessTab();
  });
});

function createCountQuestion({
  name,
  collectionId,
}: {
  name: string;
  collectionId?: number;
}) {
  return H.createQuestion({
    name,
    display: "scalar",
    collection_id: collectionId,
    query: { "source-table": ORDERS_ID, aggregation: [["count"]] },
  });
}

function createAdminsOnlyQuestion(name: string) {
  return H.createCollection({ name: "Admins only" }).then(
    ({ body: collection }) => {
      revokeCollectionFromEveryoneButAdmins(Number(collection.id));
      return createCountQuestion({
        name,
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

function previewFrame(name = NORMAL_USER_NAME) {
  return cy.findByTitle(`What ${name} sees`);
}

/** The body of the frame, once it has loaded the document that opened `loadedItem`. */
function previewFrameBody(loadedItem: string, name?: string) {
  return previewFrame(name)
    .its("0.contentDocument")
    .should((document: Document) => {
      expect(document.location.pathname).to.contain(
        `/embed/permission-preview-content/${loadedItem}`,
      );
      expect(document.readyState).to.eq("complete");
    })
    .its("body")
    .then((body) => cy.wrap(body));
}

function previewFrameWindow() {
  return previewFrame().its("0.contentWindow");
}
