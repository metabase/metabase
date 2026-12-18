import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupSearchEndpoints } from "__support__/server-mocks";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { Link } from "metabase/router";
import type { EnabledSearchModel } from "metabase-types/api";
import {
  createMockDatabase,
  createMockSearchResult,
} from "metabase-types/api/mocks";

import { TypeFilterContent } from "./TypeFilterContent";

const MODEL_NAME: Record<EnabledSearchModel, string> = {
  action: "Action",
  card: "Question",
  collection: "Collection",
  dashboard: "Dashboard",
  database: "Database",
  dataset: "Model",
  measure: "Measure",
  metric: "Metric",
  table: "Table",
  "indexed-entity": "Indexed record",
  document: "Document",
  exploration: "Research",
  transform: "Transform",
  "data-app": "Data app",
};

const TEST_TYPES: Array<EnabledSearchModel> = [
  "dashboard",
  "card",
  "dataset",
  "collection",
  "database",
  "table",
  "action",
];

const TEST_TYPE_SUBSET: Array<EnabledSearchModel> = [
  "dashboard",
  "collection",
  "database",
];

const TestTypeFilterComponent = ({
  initialValue = [],
  onChangeFilters,
}: {
  initialValue?: EnabledSearchModel[];
  onChangeFilters: jest.Mock;
}) => {
  const [value, setValue] = useState<EnabledSearchModel[]>(initialValue);

  const onChange = (selectedValues: EnabledSearchModel[]) => {
    onChangeFilters(selectedValues);
    setValue(selectedValues);
  };

  return <TypeFilterContent value={value} onChange={onChange} />;
};

const TEST_DATABASE = createMockDatabase({
  settings: {
    "database-enable-actions": true,
  },
});

const setup = async ({
  availableModels = TEST_TYPES,
  initialValue = [],
}: {
  availableModels?: EnabledSearchModel[];
  initialValue?: EnabledSearchModel[];
} = {}) => {
  setupSearchEndpoints(
    availableModels.map((type, index) =>
      createMockSearchResult({
        model: type,
        id: index + 1,
        database_id: TEST_DATABASE.id,
      }),
    ),
  );

  const onChangeFilters = jest.fn();

  renderWithProviders(
    <TestTypeFilterComponent
      onChangeFilters={onChangeFilters}
      initialValue={initialValue}
    />,
    { withRouter: true, initialRoute: "/search" },
  );

  await waitForLoaderToBeRemoved();

  return {
    onChangeFilters,
  };
};

const getCheckboxes = () => {
  return within(
    screen.getByTestId("type-filter-checkbox-group"),
  ).getAllByRole<HTMLInputElement>("checkbox");
};

describe("TypeFilterContent", () => {
  it("should display `Type` and all type labels in order", async () => {
    await setup();

    const typeFilterElements = screen.getAllByTestId("type-filter-checkbox");
    TEST_TYPES.forEach((type, index) => {
      const checkboxWrapper = within(typeFilterElements[index]);
      const checkboxValue = checkboxWrapper
        .getByRole("checkbox")
        .getAttribute("value");
      expect(checkboxValue).toEqual(type);
      expect(
        checkboxWrapper.getByLabelText(MODEL_NAME[type]),
      ).toBeInTheDocument();
    });
  });

  it("should offer Research when explorations are available", async () => {
    await setup({ availableModels: ["exploration"] });

    expect(getCheckboxes()).toHaveLength(1);
    expect(screen.getByLabelText(MODEL_NAME.exploration)).toBeInTheDocument();
  });

  it("should only offer the types the page's search has results for", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
      createMockSearchResult({ model: "card", id: 2, name: "Revenue by week" }),
      createMockSearchResult({ model: "collection", id: 3, name: "Marketing" }),
    ]);

    renderWithProviders(
      <TestTypeFilterComponent onChangeFilters={jest.fn()} />,
      { withRouter: true, initialRoute: "/search?q=revenue" },
    );
    await waitForLoaderToBeRemoved();

    expect(getCheckboxes().map((option) => option.value)).toEqual([
      "dashboard",
      "card",
    ]);
  });

  it("should say so when the search has no results", async () => {
    setupSearchEndpoints([]);

    renderWithProviders(
      <TestTypeFilterComponent onChangeFilters={jest.fn()} />,
      { withRouter: true, initialRoute: "/search?q=nothing" },
    );

    expect(
      await screen.findByText("No types match this search."),
    ).toBeInTheDocument();
    expect(screen.queryAllByRole("checkbox")).toHaveLength(0);
  });

  it("should say so when the types cannot be loaded", async () => {
    fetchMock.get("path:/api/search", 500);

    renderWithProviders(
      <TestTypeFilterComponent onChangeFilters={jest.fn()} />,
      { withRouter: true, initialRoute: "/search?q=revenue" },
    );

    expect(
      await screen.findByText("Couldn't load the types."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("No types match this search."),
    ).not.toBeInTheDocument();
  });

  it("should show how many results of each type the page's search has", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
      createMockSearchResult({ model: "card", id: 2, name: "Revenue by week" }),
      createMockSearchResult({
        model: "card",
        id: 3,
        name: "Revenue by month",
      }),
    ]);

    renderWithProviders(
      <TestTypeFilterComponent onChangeFilters={jest.fn()} />,
      { withRouter: true, initialRoute: "/search?q=revenue" },
    );
    await waitForLoaderToBeRemoved();

    const counts = screen
      .getAllByTestId("type-filter-checkbox")
      .map(
        (checkbox) => within(checkbox).getByTestId("type-count").textContent,
      );
    expect(counts).toEqual(["1", "2"]);
  });

  it("should still offer the other types when a type is selected", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
      createMockSearchResult({ model: "card", id: 2, name: "Revenue by week" }),
    ]);

    renderWithProviders(
      <TestTypeFilterComponent
        onChangeFilters={jest.fn()}
        initialValue={["card"]}
      />,
      { withRouter: true, initialRoute: "/search?q=revenue&type=card" },
    );
    await waitForLoaderToBeRemoved();

    expect(getCheckboxes().map((option) => option.value)).toEqual([
      "dashboard",
      "card",
    ]);
  });

  it("should keep a selected type listed when the search has no results of it, so it can be cleared", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
    ]);

    renderWithProviders(
      <TestTypeFilterComponent
        onChangeFilters={jest.fn()}
        initialValue={["card"]}
      />,
      { withRouter: true, initialRoute: "/search?q=revenue&type=card" },
    );
    await waitForLoaderToBeRemoved();

    expect(getCheckboxes().map((option) => option.value)).toEqual([
      "dashboard",
      "card",
    ]);
    expect(screen.getByLabelText("Question")).toBeChecked();
  });

  it("should mark counts as lower bounds and still list uncounted types when the search reached its cap", async () => {
    fetchMock.get("path:/api/search", {
      data: [],
      total: 1000,
      models: [],
      available_models: ["dashboard", "card"],
      model_counts: { card: 1000 },
      total_capped: true,
      limit: 50,
      offset: 0,
      table_db_id: null,
      engine: "search.engine/appdb",
    });

    renderWithProviders(
      <TestTypeFilterComponent onChangeFilters={jest.fn()} />,
      { withRouter: true, initialRoute: "/search?q=orders" },
    );
    await waitForLoaderToBeRemoved();

    expect(getCheckboxes().map((option) => option.value)).toEqual([
      "dashboard",
      "card",
    ]);
    expect(screen.getByTestId("type-count")).toHaveTextContent("1000+");
  });

  it("hides stale options and discards draft selections when the search changes", async () => {
    setupSearchEndpoints(
      [
        createMockSearchResult({ model: "card", id: 1, name: "Orders" }),
        createMockSearchResult({ model: "dashboard", id: 2, name: "Revenue" }),
      ],
      250,
    );
    const onChange = jest.fn();
    renderWithProviders(
      <>
        <Link to="/search?q=revenue">Next search</Link>
        <TypeFilterContent value={[]} onChange={onChange} />
      </>,
      { withRouter: true, initialRoute: "/search?q=orders" },
    );
    await userEvent.click(await screen.findByLabelText("Question"));
    await userEvent.click(screen.getByText("Next search"));
    expect(screen.queryByText("Apply")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("Question")).not.toBeInTheDocument();
    expect(await screen.findByLabelText("Dashboard")).not.toBeChecked();
    await userEvent.click(screen.getByText("Apply"));
    expect(onChange).toHaveBeenCalledWith([]);
  });

  it("omits the shared lower bound for a selected type", async () => {
    fetchMock.get("path:/api/search", {
      data: [],
      total: 6,
      model_counts: { card: 2, dashboard: 4 },
      total_capped: true,
    });
    renderWithProviders(
      <TestTypeFilterComponent
        initialValue={["card"]}
        onChangeFilters={jest.fn()}
      />,
      { withRouter: true, initialRoute: "/search?q=orders&type=card" },
    );
    expect(await screen.findByLabelText("Question")).toBeChecked();
    expect(screen.getByTestId("type-count")).toHaveTextContent("4+");
  });

  it("should show the applied types when they change while the popover is open", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
      createMockSearchResult({ model: "card", id: 2, name: "Revenue by week" }),
    ]);

    // Stands in for a URL change, such as browser Back, that applies a type while the popover is open.
    const Harness = () => {
      const [value, setValue] = useState<EnabledSearchModel[]>([]);
      return (
        <>
          <button onClick={() => setValue(["card"])}>Restore</button>
          <TypeFilterContent value={value} onChange={jest.fn()} />
        </>
      );
    };

    renderWithProviders(<Harness />, {
      withRouter: true,
      initialRoute: "/search?q=revenue",
    });
    await waitForLoaderToBeRemoved();
    expect(screen.getByLabelText("Question")).not.toBeChecked();

    await userEvent.click(screen.getByText("Restore"));

    expect(screen.getByLabelText("Question")).toBeChecked();
  });

  it("should keep an unapplied selection when the applied types only change order", async () => {
    setupSearchEndpoints([
      createMockSearchResult({ model: "dashboard", id: 1, name: "Revenue" }),
      createMockSearchResult({ model: "card", id: 2, name: "Revenue by week" }),
      createMockSearchResult({ model: "table", id: 3, name: "Revenue" }),
    ]);

    const Harness = () => {
      const [value, setValue] = useState<EnabledSearchModel[]>([
        "card",
        "table",
      ]);
      return (
        <>
          <button onClick={() => setValue(["table", "card"])}>Reorder</button>
          <TypeFilterContent value={value} onChange={jest.fn()} />
        </>
      );
    };

    renderWithProviders(<Harness />, {
      withRouter: true,
      initialRoute: "/search?q=revenue&type=card&type=table",
    });
    await waitForLoaderToBeRemoved();
    await userEvent.click(screen.getByLabelText("Dashboard"));

    await userEvent.click(screen.getByText("Reorder"));

    expect(screen.getByLabelText("Dashboard")).toBeChecked();
  });

  it("should only display available types", async () => {
    await setup({ availableModels: TEST_TYPE_SUBSET });

    const options = getCheckboxes();

    expect(options).toHaveLength(TEST_TYPE_SUBSET.length);

    options.forEach((option) => {
      expect(TEST_TYPE_SUBSET).toContain(option.value);
    });
  });

  it("should populate the filter with initial values", async () => {
    await setup({ initialValue: TEST_TYPE_SUBSET });

    const options = getCheckboxes();

    expect(options.length).toEqual(TEST_TYPES.length);

    const checkedOptions = options.filter((option) => option.checked);

    expect(checkedOptions.length).toEqual(TEST_TYPE_SUBSET.length);
    for (const checkedOption of checkedOptions) {
      expect(TEST_TYPE_SUBSET).toContain(checkedOption.value);
    }
  });

  it("should allow selecting multiple types", async () => {
    const { onChangeFilters } = await setup();
    const options = getCheckboxes();

    for (let i = 0; i < options.length; i++) {
      await userEvent.click(options[i]);
    }

    await userEvent.click(screen.getByText("Apply"));
    expect(onChangeFilters).toHaveReturnedTimes(1);
    expect(onChangeFilters).toHaveBeenLastCalledWith(TEST_TYPES);
  });

  it("should allow de-selecting multiple types", async () => {
    const { onChangeFilters } = await setup({ initialValue: TEST_TYPE_SUBSET });

    const options = getCheckboxes();
    const checkedOptions = options.filter((option) => option.checked);
    for (const checkedOption of checkedOptions) {
      await userEvent.click(checkedOption);
    }
    await userEvent.click(screen.getByText("Apply"));
    expect(onChangeFilters).toHaveReturnedTimes(1);
    expect(onChangeFilters).toHaveBeenLastCalledWith([]);
  });
});
