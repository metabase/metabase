import { USERS } from "e2e/support/cypress_data";

const { H } = cy;

const PATH = "/admin/metabot/mcp/authorizations";

/**
 * End-to-end coverage for the OAuth Authorizations admin page.
 *
 * Events are seeded through the *real* OAuth endpoints rather than stubbed, so this exercises the
 * full contract: the DCR registration write-path, the consent/decision write-path, and the admin
 * read endpoint the page consumes. `approved`/`denied` rendering paths are also covered by the
 * backend integration tests in `oauth_server/api_test.clj` and `oauth_server/api/admin_test.clj`.
 *
 * Note: `POST /oauth/register` is throttled to 10/min/IP, so we deliberately seed only a handful of
 * events here. Pagination and the event-type filter UI are covered by the page's unit test, and the
 * superuser-only permission check by `oauth_server/api/admin_test.clj`.
 */
describe("scenarios > admin > metabot > oauth authorizations", () => {
  beforeEach(() => {
    H.restore("default");
    cy.signInAsAdmin();
  });

  it("lists registration, approval, and denial events with client and user details", () => {
    H.registerOAuthClient("E2E MCP Client A");
    H.registerOAuthClient("E2E MCP Client B").then(H.approveOAuthClient);
    H.registerOAuthClient("E2E MCP Client C").then(H.denyOAuthClient);

    cy.intercept("GET", "/api/oauth/authorizations*").as("list");
    cy.visit(PATH);
    cy.wait("@list");

    // Every client's registration row renders, and each decision event lands in the same row as
    // its client (and the deciding user). Client A's row also shows the registered redirect URI.
    assertEventRow("E2E MCP Client A", "Registered", H.OAUTH_REDIRECT_URI);
    assertEventRow("E2E MCP Client B", "Registered");
    assertEventRow("E2E MCP Client C", "Registered");
    assertEventRow("E2E MCP Client B", "Approved", USERS.admin.email);
    assertEventRow("E2E MCP Client C", "Denied", USERS.admin.email);
  });

  it("does not send the long authorization URL as a Referer header on submit (#76305)", () => {
    // A long authorization URL (many scopes, PKCE challenge, etc.) sent as the Referer header on
    // the consent form POST can exceed the server's header size limit and cause a 431. The consent
    // page sets `<meta name="referrer" content="no-referrer">` so the browser omits it entirely.
    // This needs a real browser navigation (cy.visit + click) — cy.request would not replicate the
    // browser's automatic Referer behavior.
    H.registerOAuthClient("E2E Referer Client").then((client) => {
      const authorizeUrl =
        `/oauth/authorize?client_id=${client.client_id}` +
        `&redirect_uri=${encodeURIComponent(H.OAUTH_REDIRECT_URI)}` +
        `&response_type=code&scope=${encodeURIComponent(client.scope)}&state=test-state` +
        `&resource=${encodeURIComponent(H.oauthMcpResource())}`;

      // Stub a same-origin HTML response so the browser navigates to it (firing a `load` event
      // Cypress can wait on) instead of following the real 302 to the external redirect_uri, which
      // would break Cypress with a cross-origin navigation. A 204 would leave the browser on the
      // current page with no `load` event, so `cy.wait` would hang until the page-load timeout.
      cy.intercept("POST", "/oauth/authorize/decision", (req) => {
        req.reply({
          statusCode: 200,
          headers: { "content-type": "text/html" },
          body: "<html><body>ok</body></html>",
        });
      }).as("decision");

      cy.visit(authorizeUrl);
      cy.findByRole("button", { name: "Authorize" }).click();

      cy.wait("@decision").then(({ request }) => {
        expect(request.headers).to.not.have.property("referer");
      });
    });
  });
});

/**
 * Assert exactly one table row contains all of the given texts together — ties a specific event
 * (and the deciding user) to the expected client's row rather than checking page-wide counts.
 */
function assertEventRow(...texts: string[]) {
  cy.findByTestId("oauth-authorizations-table")
    .findAllByRole("row")
    .then(($rows) => {
      const matching = $rows.filter((_index, el) =>
        texts.every((text) => el.textContent?.includes(text)),
      );
      expect(matching, `row matching ${texts.join(" / ")}`).to.have.length(1);
    });
}
