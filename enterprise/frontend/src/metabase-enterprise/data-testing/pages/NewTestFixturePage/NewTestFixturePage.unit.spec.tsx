import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCreateTestFixtureEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { createMockTestFixture } from "metabase-types/api/mocks";

import { NewTestFixturePage } from "./NewTestFixturePage";

const CREATED_FIXTURE = createMockTestFixture({ id: 9, name: "People" });

type SetupOpts = {
  isRemoteSyncReadOnly?: boolean;
};

function setup({ isRemoteSyncReadOnly = false }: SetupOpts = {}) {
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-fixtures/new"
        element={<NewTestFixturePage />}
      />
      <Route
        path="/data-studio/test-fixtures/:fixtureId"
        element={<div>Fixture page</div>}
      />
    </>,
    {
      withRouter: true,
      initialRoute: Urls.newDataStudioTestFixture(),
      storeInitialState: createMockState({
        settings: mockSettings({
          "remote-sync-enabled": isRemoteSyncReadOnly,
          "remote-sync-type": isRemoteSyncReadOnly ? "read-only" : null,
        }),
      }),
    },
  );
}

async function typeName(name: string) {
  await userEvent.type(screen.getByPlaceholderText("New test fixture"), name);
  await userEvent.tab();
}

describe("NewTestFixturePage", () => {
  it("creates a fixture from the table and opens it", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "name", cast_type: "text" },
        ],
        rows: [
          { id: 1, name: "Ada" },
          { id: 2, name: null },
        ],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await userEvent.click(screen.getByRole("button", { name: "Add column" }));
    await userEvent.clear(screen.getByLabelText("Name of column 2"));
    await userEvent.type(screen.getByLabelText("Name of column 2"), "name");
    await userEvent.type(screen.getByLabelText("Row 1, name"), "Ada");
    await userEvent.click(screen.getByRole("button", { name: /Add row/ }));
    await userEvent.type(screen.getByLabelText("Row 2, id"), "2");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("create-test-fixture")).toBe(true);
  });

  it("creates a fixture from pasted CSV", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "is_active", cast_type: "boolean" },
        ],
        rows: [
          { id: 1, is_active: true },
          { id: 2, is_active: false },
        ],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await userEvent.click(screen.getByText("CSV"));
    fireEvent.change(screen.getByLabelText("Rows as CSV"), {
      target: { value: "id,is_active\n1,true\n2,false" },
    });
    expect(screen.getByText("is_active boolean")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("creates a fixture from JSON", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [{ name: "id", cast_type: "bigint" }],
        rows: [{ id: 7 }],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await userEvent.click(screen.getByText("JSON"));
    fireEvent.change(screen.getByLabelText("Columns and rows as JSON"), {
      target: {
        value:
          '{"columns": [{"name": "id", "cast_type": "bigint"}], "rows": [{"id": 7}]}',
      },
    });
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("shows why JSON cannot be read, and keeps the last valid rows", async () => {
    setup();

    await userEvent.click(screen.getByText("JSON"));
    fireEvent.change(screen.getByLabelText("Columns and rows as JSON"), {
      target: { value: '{"rows": []}' },
    });

    expect(
      screen.getByText('Give the columns as a "columns" list.'),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByText("Table"));
    expect(screen.getByLabelText("Row 1, id")).toHaveValue("1");
  });

  it("cannot save without a name", async () => {
    setup();

    await waitFor(() =>
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled(),
    );
    await typeName("People");
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
  });

  it("cannot save two columns with the same name", async () => {
    setup();

    await typeName("People");
    await userEvent.click(screen.getByRole("button", { name: "Add column" }));
    await userEvent.clear(screen.getByLabelText("Name of column 2"));
    await userEvent.type(screen.getByLabelText("Name of column 2"), "id");

    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  it("is not available when synced content is read-only", () => {
    setup({ isRemoteSyncReadOnly: true });

    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
  });
});
