import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateTestFixtureEndpoint,
  setupCreateTestFixtureEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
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
  mockGetBoundingClientRect({ width: 1000, height: 600 });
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

async function editCell(currentText: string, label: string, text: string) {
  const [cell] = within(screen.getByRole("grid")).getAllByText(currentText);
  await userEvent.click(cell);
  const input = screen.getByRole("textbox", { name: label });
  await userEvent.clear(input);
  await userEvent.type(input, `${text}{enter}`);
}

async function editColumn(
  columnName: string,
  { name, castType }: { name?: string; castType?: string },
) {
  await userEvent.click(
    screen.getByRole("button", { name: `Edit column ${columnName}` }),
  );
  if (name !== undefined) {
    await userEvent.clear(screen.getByLabelText("Name"));
    await userEvent.type(screen.getByLabelText("Name"), name);
  }
  if (castType !== undefined) {
    await userEvent.clear(screen.getByLabelText("Type"));
    await userEvent.type(screen.getByLabelText("Type"), castType);
  }
}

async function importFile(name: string, text: string) {
  const file = new File([text], name);
  file.text = async () => text;
  await userEvent.upload(screen.getByLabelText("Fixture file"), file);
}

describe("NewTestFixturePage", () => {
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("creates a fixture edited in the grid and opens it", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "name", cast_type: "text" },
        ],
        rows: [
          { id: 7, name: "Ada" },
          { id: null, name: null },
        ],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await editCell("1", "Row 1, id", "7");
    await userEvent.click(screen.getByRole("button", { name: "Add column" }));
    await editColumn("column_2", { name: "name" });
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await editCell("null", "Row 1, name", "Ada");
    await userEvent.click(screen.getByRole("button", { name: /Add row/ }));
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(fetchMock.callHistory.called("create-test-fixture")).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_created",
      target_id: CREATED_FIXTURE.id,
      result: "success",
    });
  });

  it("changes a column's type", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [{ name: "id", cast_type: "decimal(10,2)" }],
        rows: [{ id: 1 }],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await editColumn("id", { castType: "decimal(10,2)" });
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(
      within(screen.getByRole("grid")).getByText("decimal(10,2)"),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("lists every suggested type until a different one is typed", async () => {
    setup();

    await editColumn("id", {});
    await userEvent.click(screen.getByLabelText("Type"));
    expect(
      await screen.findByRole("option", { name: "timestamp" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("option", { name: "text" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("option", { name: "timestamp" }));
    expect(screen.getByLabelText("Type")).toHaveValue("timestamp");

    await userEvent.clear(screen.getByLabelText("Type"));
    await userEvent.type(screen.getByLabelText("Type"), "big");
    expect(
      await screen.findByRole("option", { name: "bigint" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("option", { name: "text" }),
    ).not.toBeInTheDocument();
  });

  it("does not let two columns share a name", async () => {
    setup();

    await userEvent.click(screen.getByRole("button", { name: "Add column" }));
    await editColumn("column_2", { name: "id" });

    expect(
      screen.getByText("Another column has this name."),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
  });

  it("does not remove the only column", async () => {
    setup();

    await editColumn("id", {});

    expect(screen.getByRole("button", { name: /Remove/ })).toBeDisabled();
  });

  it("deletes the selected rows", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [{ name: "id", cast_type: "integer" }],
        rows: [{ id: 1 }, { id: 3 }],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await userEvent.click(screen.getByRole("button", { name: /Add row/ }));
    await userEvent.click(screen.getByRole("button", { name: /Add row/ }));
    await editCell("null", "Row 2, id", "2");
    await editCell("null", "Row 3, id", "3");
    await userEvent.click(screen.getByLabelText("Select row 2"));
    expect(screen.getByText("1 row selected")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Delete" }));
    expect(screen.queryByText("1 row selected")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("creates a fixture from an imported CSV file and guesses its types", async () => {
    setupCreateTestFixtureEndpoint(
      {
        name: "People",
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "is_active", cast_type: "boolean" },
          { name: "note", cast_type: "text" },
        ],
        rows: [
          { id: 1, is_active: true, note: "" },
          { id: 2, is_active: false, note: null },
        ],
      },
      CREATED_FIXTURE,
    );
    setup();

    await typeName("People");
    await importFile("people.csv", 'id,is_active,note\n1,true,""\n2,false,\n');
    const grid = screen.getByRole("grid");
    expect(await within(grid).findByText("is_active")).toBeInTheDocument();
    expect(within(grid).getByText("boolean")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(2);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_imported",
      event_detail: "csv",
      result: "success",
    });
  });

  it("creates a fixture from an imported JSON file", async () => {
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
    await importFile(
      "people.json",
      '{"columns": [{"name": "id", "cast_type": "bigint"}], "rows": [{"id": 7}]}',
    );
    expect(
      await within(screen.getByRole("grid")).findByText("bigint"),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_imported",
      event_detail: "json",
      result: "success",
    });
  });

  it("explains why a file cannot be imported and keeps the fixture", async () => {
    setup();

    await importFile("people.json", '{"rows": []}');

    expect(
      await screen.findByText(
        'Couldn\'t import people.json: Give the columns as a "columns" list.',
      ),
    ).toBeInTheDocument();
    expect(
      within(screen.getByRole("grid")).getByText("integer"),
    ).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_fixture_imported",
      event_detail: "json",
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

  it("is not available when synced content is read-only", () => {
    setup({ isRemoteSyncReadOnly: true });

    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
  });
});
