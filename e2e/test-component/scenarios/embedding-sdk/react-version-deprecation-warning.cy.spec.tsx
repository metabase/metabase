import { StaticQuestion } from "@metabase/embedding-sdk-react";
import * as React from "react";

import { ORDERS_QUESTION_ID } from "e2e/support/cypress_sample_instance_data";
import { getSdkRoot } from "e2e/support/helpers/e2e-embedding-sdk-helpers";
import {
  mountSdkContent,
  sdkBundleCleanup,
} from "e2e/support/helpers/embedding-sdk-component-testing";
import { signInAsAdminAndEnableEmbeddingSdk } from "e2e/support/helpers/embedding-sdk-testing";
import { mockAuthProviderAndJwtSignIn } from "e2e/support/helpers/embedding-sdk-testing/embedding-sdk-helpers";

const REACT_VERSION_WARNING =
  "This application uses React 19.1.0, which Metabase 67 will no longer support. Please upgrade your application to React 19.2 or later.";

describe("scenarios > embedding-sdk > react-version-deprecation-warning", () => {
  beforeEach(() => {
    // The bundle reads the host React version when it loads, so each test
    // loads it again.
    sdkBundleCleanup();

    signInAsAdminAndEnableEmbeddingSdk();

    cy.signOut();

    mockAuthProviderAndJwtSignIn();

    cy.window().then((win) => {
      cy.spy(win.console, "warn").as("consoleWarn");
    });
  });

  it("warns on localhost when the host app runs React 19.1", () => {
    fakeHostReactVersion("19.1.0");

    mountSdkContent(<StaticQuestion questionId={ORDERS_QUESTION_ID} />);

    getSdkRoot().findByText("Product ID").should("exist");

    cy.findByTestId("sdk-usage-problem-indicator").click();

    cy.findByTestId("sdk-usage-problem-card").should(
      "contain.text",
      REACT_VERSION_WARNING,
    );

    cy.get("@consoleWarn").should(
      "have.been.calledWithMatch",
      REACT_VERSION_WARNING,
    );
  });

  it("warns on localhost about Metabase 66 when the host app runs React 18", () => {
    fakeHostReactVersion("18.3.1");

    mountSdkContent(<StaticQuestion questionId={ORDERS_QUESTION_ID} />);

    getSdkRoot().findByText("Product ID").should("exist");

    cy.findByTestId("sdk-usage-problem-indicator").click();

    cy.findByTestId("sdk-usage-problem-card").should(
      "contain.text",
      "This application uses React 18.3.1, which Metabase 66 will no longer support.",
    );
  });

  it("does not warn when the host app runs React 19.2", () => {
    fakeHostReactVersion("19.2.0");

    mountSdkContent(<StaticQuestion questionId={ORDERS_QUESTION_ID} />);

    getSdkRoot().findByText("Product ID").should("exist");

    cy.findByTestId("sdk-usage-problem-indicator").should("not.exist");

    cy.get("@consoleWarn").should(
      "not.have.been.calledWithMatch",
      /This application uses React/,
    );
  });
});

// Only the version string is faked: the bundle reads the host's React from
// this global when it loads, while the test keeps rendering with the real one.
function fakeHostReactVersion(version: string) {
  cy.window().then((win) => {
    Object.assign(win, { METABASE_REACT: { ...React, version } });
  });
}
