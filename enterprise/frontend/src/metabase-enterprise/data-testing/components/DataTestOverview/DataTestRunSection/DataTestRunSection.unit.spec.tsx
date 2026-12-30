import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import * as Urls from "metabase/urls";
import type { DataTestDatabaseRefusal } from "metabase-types/api";
import {
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
  createMockVersion,
} from "metabase-types/api/mocks";

import { DataTestRunSection } from "./DataTestRunSection";

const DATABASE_ID = 7;

const NO_WRITABLE_CONNECTION: DataTestDatabaseRefusal = {
  message: "Action tests on this database require a writable connection.",
  error_code: "action-test.shared-write-login",
  database_id: DATABASE_ID,
};

const ROUTING: DataTestDatabaseRefusal = {
  message: "Data tests can't run on a database that uses database routing.",
  error_code: "action-test.routing-database",
  database_id: DATABASE_ID,
};

type SetupOpts = {
  databaseRefusal: DataTestDatabaseRefusal | null;
  isAdmin: boolean;
  hasWritableConnectionFeature?: boolean;
  showMetabaseLinks?: boolean;
};

function setup({
  databaseRefusal,
  isAdmin,
  hasWritableConnectionFeature = true,
  showMetabaseLinks = true,
}: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({
      whitelabel: true,
      writable_connection: hasWritableConnectionFeature,
    }),
    "show-metabase-links": showMetabaseLinks,
    version: createMockVersion({ tag: "v1.66.4" }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");
  setupDatabaseEndpoints(
    createMockDatabase({ id: DATABASE_ID, name: "Analytics" }),
  );
  renderWithProviders(
    <DataTestRunSection
      lastRun={null}
      databaseRefusal={databaseRefusal}
      description=""
      runsUrl="/runs"
      runButton={null}
      testType="action"
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings,
      }),
    },
  );
}

describe("DataTestRunSection", () => {
  it("links an admin to the database's writable connection, naming the database, when the database has none", async () => {
    setup({ databaseRefusal: NO_WRITABLE_CONNECTION, isAdmin: true });

    await waitFor(() =>
      expect(
        screen.getByTestId("data-test-database-refusal"),
      ).toHaveTextContent(
        `${NO_WRITABLE_CONNECTION.message} Set up a writable connection for Analytics.`,
      ),
    );
    expect(
      screen.getByRole("link", { name: "Set up a writable connection" }),
    ).toHaveAttribute("href", Urls.editDatabaseWritableConnection(DATABASE_ID));
  });

  it("does not link to the writable connection when the plan doesn't include writable connections", () => {
    setup({
      databaseRefusal: NO_WRITABLE_CONNECTION,
      isAdmin: true,
      hasWritableConnectionFeature: false,
    });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      NO_WRITABLE_CONNECTION.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it("does not link a user who isn't an admin to the database", () => {
    setup({ databaseRefusal: NO_WRITABLE_CONNECTION, isAdmin: false });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      NO_WRITABLE_CONNECTION.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it("does not link to the writable connection for a refusal it can't fix", () => {
    setup({ databaseRefusal: ROUTING, isAdmin: true });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      ROUTING.message,
    );
    expect(
      screen.queryByRole("link", { name: /Set up a writable connection/ }),
    ).not.toBeInTheDocument();
  });

  it.each([
    {
      name: "no writable connection",
      databaseRefusal: NO_WRITABLE_CONNECTION,
      href: "https://www.metabase.com/docs/v0.66/databases/writable-connection?utm_source=product&utm_medium=docs&utm_campaign=data_testing&utm_content=test_run-writable_connection&source_plan=pro-self-hosted",
    },
    {
      name: "database routing",
      databaseRefusal: ROUTING,
      href: "https://www.metabase.com/docs/v0.66/data-modeling/tools/tests?utm_source=product&utm_medium=docs&utm_campaign=data_testing&utm_content=test_run-prerequisites&source_plan=pro-self-hosted#prerequisites-and-permissions-for-tests",
    },
  ])(
    "links a refusal for $name to its page in the running version's docs",
    ({ databaseRefusal, href }) => {
      setup({ databaseRefusal, isAdmin: false });

      expect(screen.getByRole("link", { name: "Learn more" })).toHaveAttribute(
        "href",
        href,
      );
    },
  );

  it("does not link to the docs when the instance hides Metabase links", () => {
    setup({
      databaseRefusal: NO_WRITABLE_CONNECTION,
      isAdmin: false,
      showMetabaseLinks: false,
    });

    expect(screen.getByTestId("data-test-database-refusal")).toHaveTextContent(
      NO_WRITABLE_CONNECTION.message,
    );
    expect(
      screen.queryByRole("link", { name: "Learn more" }),
    ).not.toBeInTheDocument();
  });

  it("shows no refusal when the database allows runs", () => {
    setup({ databaseRefusal: null, isAdmin: true });

    expect(
      screen.queryByTestId("data-test-database-refusal"),
    ).not.toBeInTheDocument();
  });
});
