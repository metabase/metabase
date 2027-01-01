import { DataApp, InteractiveQuestion } from "@metabase/embedding-sdk-react";
import { useState } from "react";

import { ORDERS_QUESTION_ID } from "e2e/support/cypress_sample_instance_data";
import type { EmbeddedDataApp } from "e2e/support/helpers";
import { getSdkRoot } from "e2e/support/helpers/e2e-embedding-sdk-helpers";
import { mountSdkContent } from "e2e/support/helpers/embedding-sdk-component-testing/component-embedding-sdk-helpers";
import {
  getSignedJwtForUser,
  mockAuthProviderAndJwtSignIn,
  restoreAndSignInAsAdminWithEmbeddingSdk,
} from "e2e/support/helpers/embedding-sdk-testing";
import type { MetabaseEmbeddingSessionToken } from "metabase/embedding-sdk/types/refresh-token";
import { defer } from "metabase/utils/promise";

const { H } = cy;

const APP_FRAME = 'iframe[data-metabase-embed="true"]';

describe("scenarios > embedding-sdk > data app component", () => {
  let removeSessionListener = () => {};

  beforeEach(() => {
    restoreAndSignInAsAdminWithEmbeddingSdk();
    H.updateSetting("enable-embedding-modular", true);
    H.createEmbeddedDataApp().as("app");

    cy.signOut();

    cy.intercept("POST", "/auth/sso").as("ssoSession");
    cy.intercept("POST", "/api/card/*/query").as("nativeQuery");

    cy.intercept("POST", "/api/dataset", (request) => {
      if (request.headers["x-metabase-client"] !== "data-app") {
        request.alias = "nativeQuery";
        return;
      }

      // same-origin requests keep the iframe's route in the `Referer` header.
      const { pathname } = new URL(String(request.headers.referer));

      if (pathname.endsWith("/orders/details")) {
        request.alias = "appOrderDetailsQuery";
      } else if (pathname.endsWith("/orders")) {
        request.alias = "appOrdersQuery";
      }
    });
  });

  afterEach(() => {
    removeSessionListener();
    removeSessionListener = () => {};
  });

  it("shares the session across data app iframes and SDK components", () => {
    cy.then(() => getSignedJwtForUser({ expiredInSeconds: 60 })).then((jwt) =>
      mockAuthProviderAndJwtSignIn(undefined, { jwt }),
    );

    cy.log("mount two app frames and an interactive question");
    cy.get<EmbeddedDataApp>("@app").then(({ slug }) =>
      mountSdkContent(
        <>
          <DataApp path={`${slug}/orders`} height={300} />
          <DataApp path={`${slug}/orders/details?tab=summary`} height={300} />

          <InteractiveQuestion questionId={ORDERS_QUESTION_ID} height={400} />
        </>,
      ),
    );

    for (const index of [0, 1]) {
      dataAppIframe(index)
        .findByLabelText("Order count", { timeout: 30_000 })
        .should("have.text", "18760");
    }

    cy.wait<unknown, MetabaseEmbeddingSessionToken>("@ssoSession")
      .its("response.body")
      .as("initialSession");

    cy.log("uses the same session across all queries");
    checkQuerySessions("@initialSession");
    H.tableInteractive().should("contain", "Product ID");
    cy.get("@ssoSession.all").should("have.length", 1);

    getSdkRoot().findByText("Group").click();
    getSdkRoot().findByRole("dialog").should("be.visible");

    cy.log("expire the current session");
    const sessionRequests = trackFrameSessionRequests();
    expireProviderAndFrameSessions("@initialSession");

    const refresh = defer();

    mockAuthProviderAndJwtSignIn(undefined, {
      waitForPromise: () => refresh.promise,
    });

    getSdkRoot().findByRole("dialog").contains(/^ID$/).click();
    getSdkRoot().findByText("Doing science...").should("exist");

    for (const index of [0, 1]) {
      dataAppIframe(index)
        .findByRole("button", { name: "Refresh orders" })
        .click();
    }

    cy.log("wait until both iframes requests a refresh");
    cy.wrap(sessionRequests, { log: false }).should("have.property", "size", 2);

    cy.log("resolves the session refresh");
    cy.then(() => refresh.resolve());

    cy.wait<unknown, MetabaseEmbeddingSessionToken>("@ssoSession")
      .its("response.body")
      .as("refreshedSession");

    checkQuerySessions("@refreshedSession");

    cy.log("session should be refreshed in interactive question");
    H.tableInteractiveHeader()
      .findByText("ID", { exact: true })
      .should("be.visible");

    cy.log("session should be refreshed in both data app iframes");
    for (const index of [0, 1]) {
      dataAppIframe(index)
        .findByLabelText("Order count")
        .should("have.text", "18760");
    }

    cy.get("@ssoSession.all").should("have.length", 2);
  });

  it("navigates within the app when the host changes the path", () => {
    mockAuthProviderAndJwtSignIn();

    cy.get<EmbeddedDataApp>("@app").then(({ slug }) =>
      mountSdkContent(<HostWithNavigation slug={slug} />),
    );

    appIframe()
      .findByLabelText("Order count", { timeout: 30_000 })
      .should("have.text", "18760");

    appIframe().findByTestId("current-pathname").should("have.text", "/orders");
    appIframe().findByLabelText("Notes").type("Keep this note");

    cy.log("host navigates to another route of the same app");
    cy.findByRole("button", { name: "Host: order details" }).click();

    appIframe()
      .findByTestId("current-pathname")
      .should("have.text", "/orders/details");

    cy.get<HTMLIFrameElement>(APP_FRAME)
      .its("0.contentWindow.location.search")
      .should("eq", "?tab=summary");

    cy.log("iframe is not reloaded");
    appIframe().findByLabelText("Notes").should("have.value", "Keep this note");

    cy.log("host navigates back");
    cy.findByRole("button", { name: "Host: orders" }).click();

    appIframe().findByTestId("current-pathname").should("have.text", "/orders");

    cy.get<HTMLIFrameElement>(APP_FRAME)
      .its("0.contentWindow.location.search")
      .should("eq", "");

    appIframe().findByLabelText("Notes").should("have.value", "Keep this note");
  });

  it("navigates back to the host's path after the user navigates inside the app", () => {
    mockAuthProviderAndJwtSignIn();

    cy.get<EmbeddedDataApp>("@app").then(({ slug }) => {
      mountSdkContent(<HostWithNavigation slug={slug} />);

      appIframe()
        .findByLabelText("Order count", { timeout: 30_000 })
        .should("have.text", "18760");

      cy.log("user navigates inside the app");
      appIframe().findByRole("button", { name: "Order details" }).click();

      appIframe()
        .findByTestId("current-pathname")
        .should("have.text", "/orders/details");

      cy.log("host path follows the app");
      cy.findByTestId("host-path").should(
        "have.text",
        `${slug}/orders/details?tab=summary`,
      );

      cy.log("host navigates back to its previous path");
      cy.findByRole("button", { name: "Host: orders" }).click();

      appIframe()
        .findByTestId("current-pathname")
        .should("have.text", "/orders");

      cy.findByTestId("host-path").should("have.text", `${slug}/orders`);
    });
  });

  function trackFrameSessionRequests() {
    const requests = new Set<MessageEventSource>();

    cy.get<HTMLIFrameElement>(APP_FRAME)
      .should("have.length", 2)
      .then(($frames) => {
        const frameWindows = new Set<MessageEventSource | null>(
          $frames.toArray().map((frame) => frame.contentWindow),
        );

        cy.window().then((win) => {
          const onMessage = (event: MessageEvent) => {
            if (
              event.data?.type === "metabase.embed.requestSessionToken" &&
              event.source !== null &&
              frameWindows.has(event.source)
            ) {
              requests.add(event.source);
            }
          };

          win.addEventListener("message", onMessage);

          removeSessionListener = () =>
            win.removeEventListener("message", onMessage);
        });
      });

    return requests;
  }
});

function HostWithNavigation({ slug }: { slug: string }) {
  const [path, setPath] = useState(`${slug}/orders`);

  return (
    <>
      <button type="button" onClick={() => setPath(`${slug}/orders`)}>
        Host: orders
      </button>

      <button
        type="button"
        onClick={() => setPath(`${slug}/orders/details?tab=summary`)}
      >
        Host: order details
      </button>

      <p data-testid="host-path">{path}</p>
      <DataApp path={path} onPathChange={setPath} height={300} />
    </>
  );
}

const appIframe = () => dataAppIframe(0, 1);

const expireProviderAndFrameSessions = (sessionAlias: string) =>
  cy.get<MetabaseEmbeddingSessionToken>(sessionAlias).then(({ exp }) => {
    expect(exp).to.be.a("number");

    // stub `Date.now` on the host to be beyond session expiry time
    const expiredNow = (Number(exp) + 5) * 1000;
    cy.window().then((win) => cy.stub(win.Date, "now").returns(expiredNow));

    cy.get<HTMLIFrameElement>(APP_FRAME).each(($frame) => {
      cy.wrap($frame)
        .its("0.contentWindow")
        .then((win: Cypress.AUTWindow) => {
          // stub `Date.now` on each iframe as well
          cy.stub(win.Date, "now").returns(expiredNow);
        });
    });
  });

const dataAppIframe = (index: number, count = 2) =>
  cy
    .get<HTMLIFrameElement>(APP_FRAME)
    .should("have.length", count)
    .eq(index)
    .its("0.contentDocument.body")
    .should("not.be.empty")
    .then(cy.wrap);

const checkQuerySessions = (sessionAlias: string) =>
  cy.get<MetabaseEmbeddingSessionToken>(sessionAlias).then(({ id }) => {
    for (const alias of [
      "@nativeQuery",
      "@appOrdersQuery",
      "@appOrderDetailsQuery",
    ]) {
      cy.wait(alias).then(({ request, response }) => {
        expect(request.headers["x-metabase-session"]).to.eq(id);
        expect(response?.statusCode).to.eq(202);
      });
    }
  });
