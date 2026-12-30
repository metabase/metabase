import { setupEnginesEndpoint } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { DatabaseData, Engine } from "metabase-types/api";
import {
  createMockEngine,
  createMockEngineField,
  createMockEngines,
} from "metabase-types/api/mocks";

import { DatabaseEditConnectionForm } from "./DatabaseEditConnectionForm";

interface SetupOpts {
  database?: Partial<DatabaseData>;
  isAttachedDWH?: boolean;
  engines?: Record<string, Engine>;
  initialRoute?: string;
}

function setup({
  database,
  isAttachedDWH = false,
  engines = createMockEngines(),
  initialRoute,
}: SetupOpts = {}) {
  setupEnginesEndpoint(engines);

  const storeInitialState = createMockState();

  renderWithProviders(
    <Route
      path="/"
      element={
        <DatabaseEditConnectionForm
          database={database}
          isAttachedDWH={isAttachedDWH}
          onSubmitted={jest.fn()}
          onCancel={jest.fn()}
          formLocation="admin"
        />
      }
    />,
    { withRouter: true, initialRoute, storeInitialState },
  );
}

describe("DatabaseEditConnectionForm", () => {
  it("renders the editable connection form for an ordinary database", async () => {
    setup({ database: { id: 1, engine: "postgres" } });

    expect(await screen.findByTestId("database-form")).toBeInTheDocument();
    expect(screen.queryByText(/cannot be edited/i)).not.toBeInTheDocument();
  });

  it("replaces the form with an explanation for the sample database", () => {
    setup({ database: { id: 1, is_sample: true, engine: "postgres" } });

    expect(screen.queryByTestId("database-form")).not.toBeInTheDocument();
    expect(
      screen.getByText("The sample database cannot be edited."),
    ).toBeInTheDocument();
  });

  it("replaces the form with an explanation for an attached DWH", () => {
    setup({ database: { id: 1, engine: "postgres" }, isAttachedDWH: true });

    expect(screen.queryByTestId("database-form")).not.toBeInTheDocument();
    expect(
      screen.getByText(/managed by Metabase Cloud and cannot be modified/i),
    ).toBeInTheDocument();
  });

  it("focuses the field named in the URL hash, as links to the connection settings ask", async () => {
    setup({
      database: { id: 1, engine: "postgres", details: { user: "metabase" } },
      engines: createMockEngines({
        postgres: createMockEngine({
          "details-fields": [
            createMockEngineField({
              name: "host",
              "display-name": "Host",
              placeholder: "name.database.com",
            }),
            createMockEngineField({
              name: "user",
              "display-name": "Username",
              placeholder: "username",
            }),
            createMockEngineField({
              name: "password",
              "display-name": "Password",
              type: "password",
              placeholder: "••••••••",
            }),
          ],
        }),
      }),
      initialRoute: "/#user",
    });

    expect(await screen.findByPlaceholderText("username")).toHaveFocus();
    expect(screen.getByPlaceholderText("name.database.com")).not.toHaveFocus();
  });
});
