import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateTestFixtureEndpoint,
  setupCreateTestFixtureEndpointError,
} from "__support__/server-mocks";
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

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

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
      <Route
        path="/data-studio/test-fixtures"
        element={<div>Fixture list</div>}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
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
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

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
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_created",
      target_id: CREATED_FIXTURE.id,
      event_detail: "table",
      result: "success",
    });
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
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_created",
      target_id: CREATED_FIXTURE.id,
      event_detail: "csv",
      result: "success",
    });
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
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_created",
      target_id: CREATED_FIXTURE.id,
      event_detail: "json",
      result: "success",
    });
  });

  it("shows why JSON cannot be read, and blocks saving and switching views until it can", async () => {
    setup();

    await typeName("People");
    await userEvent.click(screen.getByText("JSON"));
    const jsonInput = screen.getByLabelText("Columns and rows as JSON");
    fireEvent.change(jsonInput, { target: { value: '{"rows": []}' } });

    expect(
      screen.getByText('Give the columns as a "columns" list.'),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    expect(screen.getByRole("radio", { name: "Table" })).toBeDisabled();

    fireEvent.change(jsonInput, {
      target: {
        value:
          '{"columns": [{"name": "id", "cast_type": "integer"}], "rows": [{"id": 3}]}',
      },
    });
    await userEvent.click(screen.getByText("Table"));
    expect(screen.getByLabelText("Row 1, id")).toHaveValue("3");
  });

  it("guesses the types of CSV columns typed key by key", async () => {
    setup();

    await userEvent.click(screen.getByText("CSV"));
    const csvInput = screen.getByLabelText("Rows as CSV");
    await userEvent.clear(csvInput);
    await userEvent.type(csvInput, "n,flag{enter}1,true");

    expect(screen.getByText("n integer")).toBeInTheDocument();
    expect(screen.getByText("flag boolean")).toBeInTheDocument();
  });

  it("creates a fixture from an uploaded CSV file", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [{ name: "id", cast_type: "integer" }],
        rows: [{ id: 5 }],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await userEvent.click(screen.getByText("CSV"));
    const file = new File(["id\n5\n"], "people.csv", { type: "text/csv" });
    file.text = async () => "id\n5\n";
    await userEvent.upload(screen.getByLabelText("CSV file"), file);
    await waitFor(() =>
      expect(screen.getByLabelText("Rows as CSV")).toHaveValue("id\n5\n"),
    );
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_csv_uploaded",
      result: "success",
    });
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(2);
    expect(trackSimpleEvent).toHaveBeenLastCalledWith({
      event: "data_test_fixture_created",
      target_id: CREATED_FIXTURE.id,
      event_detail: "csv",
      result: "success",
    });
  });

  it("shows why an uploaded CSV file cannot be read", async () => {
    setup();

    await userEvent.click(screen.getByText("CSV"));
    const file = new File(["id,name\n5\n"], "people.csv", {
      type: "text/csv",
    });
    file.text = async () => "id,name\n5\n";
    await userEvent.upload(screen.getByLabelText("CSV file"), file);

    expect(
      await screen.findByText(
        "Line 2 has a different number of values than the first line.",
      ),
    ).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_csv_uploaded",
      result: "failure",
    });
  });

  it("saves the name trimmed", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [{ name: "id", cast_type: "integer" }],
        rows: [{ id: 1 }],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("  People  ");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("stays on the page and shows why the fixture could not be created", async () => {
    setupCreateTestFixtureEndpointError("A fixture named People exists.");
    setup();

    await typeName("People");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText("A fixture named People exists."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Fixture page")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_created",
      target_id: null,
      event_detail: "table",
      result: "failure",
    });
  });

  it("asks before leaving with unsaved changes", async () => {
    setup();

    await typeName("People");
    await userEvent.click(screen.getByRole("link", { name: "Test fixtures" }));

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Fixture list")).not.toBeInTheDocument();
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
