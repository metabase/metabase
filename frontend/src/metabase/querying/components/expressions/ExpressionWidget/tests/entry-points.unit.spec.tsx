jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import { setupDatabaseEndpoints } from "__support__/server-mocks";
import {
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { AggregationPicker } from "metabase/querying/common/components/AggregationPicker";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker";
import { AggregateStep } from "metabase/querying/notebook/components/AggregateStep";
import {
  type AiFormulaGenerator,
  AiFormulaGeneratorProvider,
} from "metabase/querying/notebook/components/AiFormulaGeneratorProvider";
import { ExpressionStep } from "metabase/querying/notebook/components/ExpressionStep/ExpressionStep";
import { FilterStep } from "metabase/querying/notebook/components/FilterStep";
import { NotebookEditorProvider } from "metabase/querying/notebook/components/NotebookEditorProvider";
import { createMockNotebookStep } from "metabase/querying/notebook/test-utils";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { Database } from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  getEditorValue,
  getEditorView,
  pressKey,
  typeText,
  waitForCompletions,
  waitForHelpTextExample,
  waitForValidationDebounce,
} from "./setup";

function createOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
}

type SetupOpts = {
  query?: Lib.Query;
  database?: Database;
};

function setupExpressionStep({
  query = createOrdersQuery(),
  database = createSampleDatabase(),
}: SetupOpts = {}) {
  const step = createMockNotebookStep({ type: "expression", query });
  setupDatabaseEndpoints(database);
  renderWithProviders(
    <NotebookEditorProvider>
      <ExpressionStep
        step={step}
        color="background_surface-brand-strong"
        stageIndex={step.stageIndex}
        query={step.query}
        updateQuery={jest.fn<Promise<void>, [Lib.Query]>()}
        isLastOpened={false}
        reportTimezone="UTC"
      />
    </NotebookEditorProvider>,
  );
}

function setupFilterPicker({
  query = createOrdersQuery(),
  database = createSampleDatabase(),
}: SetupOpts = {}) {
  setupDatabaseEndpoints(database);
  renderWithProviders(
    <FilterPicker query={query} stageIndex={0} onSelect={jest.fn()} />,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [database] }),
      }),
    },
  );
}

function setupAggregationPicker({
  query = createOrdersQuery(),
  database = createSampleDatabase(),
}: SetupOpts = {}) {
  setupDatabaseEndpoints(database);
  renderWithProviders(
    <AggregationPicker
      query={query}
      stageIndex={0}
      operators={Lib.availableAggregationOperators(query, 0)}
      allowCustomExpressions
      onQueryChange={jest.fn()}
    />,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [database] }),
      }),
    },
  );
}

const AVAILABLE_AI_GENERATOR: AiFormulaGenerator = {
  access: "available",
  generate: async () => ({ status: "cancelled" }),
};

function setupClauseStep({
  query = createOrdersQuery(),
  database = createSampleDatabase(),
  type = "summarize",
  aiGenerator,
}: SetupOpts & {
  type?: "summarize" | "filter";
  aiGenerator?: AiFormulaGenerator;
} = {}) {
  const step = createMockNotebookStep({ type, query });
  const StepComponent = type === "filter" ? FilterStep : AggregateStep;
  setupDatabaseEndpoints(database);
  const notebookStep = (
    <NotebookEditorProvider>
      <StepComponent
        step={step}
        color="core-summarize"
        stageIndex={step.stageIndex}
        query={step.query}
        updateQuery={jest.fn<Promise<void>, [Lib.Query]>()}
        isLastOpened={false}
        reportTimezone="UTC"
      />
    </NotebookEditorProvider>
  );
  renderWithProviders(
    aiGenerator ? (
      <AiFormulaGeneratorProvider generator={aiGenerator}>
        {notebookStep}
      </AiFormulaGeneratorProvider>
    ) : (
      notebookStep
    ),
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [database] }),
        qb: createMockQueryBuilderState({ card: createMockCard() }),
      }),
    },
  );
}

/** Resolves with the editor content once it has the focus. */
async function findFocusedEditor() {
  await screen.findByTestId("custom-expression-query-editor");
  const content = await waitFor(() => getEditorView().contentDOM);
  await waitFor(() => expect(content).toHaveFocus());
  return content;
}

describe("ExpressionWidget > entry points > focus (metabase#54722)", () => {
  it("should focus the editor when adding a custom column", async () => {
    setupExpressionStep();

    await userEvent.click(screen.getByRole("img", { name: "add icon" }));

    expect(await findFocusedEditor()).toHaveAttribute("role", "textbox");
  });

  it("should focus the editor when opening a custom filter", async () => {
    setupFilterPicker();

    await userEvent.click(await screen.findByText("Custom Expression"));

    expect(await findFocusedEditor()).toHaveAttribute("role", "textbox");
  });

  it("should name the editor of a new custom column", async () => {
    setupExpressionStep();

    await userEvent.click(screen.getByRole("img", { name: "add icon" }));

    expect(
      await screen.findByRole("textbox", { name: "Expression" }),
    ).toBeInTheDocument();
  });

  it("should focus the editor when opening a custom aggregation", async () => {
    setupAggregationPicker();

    await userEvent.click(await screen.findByText("Custom Expression"));

    expect(await findFocusedEditor()).toHaveAttribute("role", "textbox");
  });
});

describe("ExpressionWidget > entry points > aggregation picker search", () => {
  it("should start a new summary with the template of a function picked from the search", async () => {
    setupClauseStep({
      database: createSampleDatabase({
        features: [...COMMON_DATABASE_FEATURES, "distinct-where"],
      }),
    });

    await userEvent.click(screen.getByText("Pick a function or metric"));
    await userEvent.type(screen.getByPlaceholderText("Find..."), "Distinc");
    expect(
      screen.getByRole("option", { name: "Number of distinct values of ..." }),
    ).toBeInTheDocument();
    await userEvent.click(await screen.findByText("DistinctIf"));

    await findFocusedEditor();
    expect(getEditorValue()).toBe("DistinctIf(column, condition)");
    expect(screen.getByText("New summary")).toBeInTheDocument();
    expect(screen.queryByPlaceholderText("Find...")).not.toBeInTheDocument();
  });
});

describe("ExpressionWidget > entry points > filter picker search", () => {
  const template = "between(column, start, end)";
  const prompt = "Add filters to narrow your answer";

  async function pickFunction(addButton: HTMLElement) {
    await userEvent.click(addButton);
    await userEvent.type(
      await screen.findByPlaceholderText("Find..."),
      "between(",
    );
  }

  it("should start a new filter with the selected function template and hide the add control", async () => {
    setupClauseStep({ type: "filter" });

    await pickFunction(screen.getByText(prompt));
    await findFocusedEditor();
    expect(getEditorValue()).toBe(template);
    expect(screen.getByText("New filter")).toBeInTheDocument();
    expect(screen.queryByText(prompt)).not.toBeInTheDocument();
    expect(screen.queryByLabelText("add icon")).not.toBeInTheDocument();
  });

  it("should only replace an edit to an existing filter with the selected template after discard", async () => {
    const query = Lib.filter(
      createOrdersQuery(),
      0,
      Lib.expressionClause(">", [1, 0]),
    );
    setupClauseStep({ type: "filter", query });

    await userEvent.click(screen.getByText("1 is greater than 0"));
    await findFocusedEditor();
    await pressKey("Home");
    await typeText("2");
    expect(getEditorValue()).toBe("21 > 0");

    await pickFunction(screen.getByLabelText("add icon"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(getEditorValue()).toBe("21 > 0");

    await pickFunction(screen.getByLabelText("add icon"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    await waitFor(() => expect(getEditorValue()).toBe(template));
  });
});

describe("ExpressionWidget > entry points > function templates with Ask AI", () => {
  it("should start a filter function picked from the search in code, and type into its first placeholder", async () => {
    setupClauseStep({ type: "filter", aiGenerator: AVAILABLE_AI_GENERATOR });

    await userEvent.click(
      screen.getByText("Add filters to narrow your answer"),
    );
    await userEvent.type(
      await screen.findByPlaceholderText("Find..."),
      "between(",
    );
    await findFocusedEditor();
    await typeText("T");

    expect(getEditorValue()).toBe("between(T, start, end)");
    expect(
      screen.queryByRole("textbox", { name: "Prompt for AI" }),
    ).not.toBeInTheDocument();
  });

  it("should start a summary function picked from the search in code, and type into its first placeholder", async () => {
    setupClauseStep({
      database: createSampleDatabase({
        features: [...COMMON_DATABASE_FEATURES, "distinct-where"],
      }),
      aiGenerator: AVAILABLE_AI_GENERATOR,
    });

    await userEvent.click(screen.getByText("Pick a function or metric"));
    await userEvent.type(screen.getByPlaceholderText("Find..."), "Distinc");
    await userEvent.click(await screen.findByText("DistinctIf"));
    await findFocusedEditor();
    await typeText("T");

    expect(getEditorValue()).toBe("DistinctIf(T, condition)");
    expect(
      screen.queryByRole("textbox", { name: "Prompt for AI" }),
    ).not.toBeInTheDocument();
  });

  it("should start a blank custom filter in Ask AI", async () => {
    setupClauseStep({ type: "filter", aiGenerator: AVAILABLE_AI_GENERATOR });

    await userEvent.click(
      screen.getByText("Add filters to narrow your answer"),
    );
    await userEvent.click(await screen.findByText("Custom Expression"));

    expect(
      await screen.findByRole("textbox", { name: "Prompt for AI" }),
    ).toHaveFocus();
  });
});

describe("ExpressionWidget > entry points > metrics (metabase#55300)", () => {
  function createOrdersQueryWithMetric() {
    const metric = createMockCard({
      id: 1,
      name: "Count",
      type: "metric",
      description: "A metric",
      table_id: ORDERS_ID,
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
          },
        ],
      }),
    });
    const database = createSampleDatabase({
      tables: [
        createOrdersTable({ metrics: [metric] }),
        createPeopleTable(),
        createProductsTable(),
        createReviewsTable(),
      ],
    });
    const provider = createMetadataProvider({
      databaseId: database.id,
      metadata: createMockMetadata({
        databases: [database],
        questions: [metric],
      }),
    });
    const query = Lib.createTestQuery(provider, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    });
    return { query, database };
  }

  it("should tell a metric from an aggregation without arguments", async () => {
    const { query, database } = createOrdersQueryWithMetric();
    setupAggregationPicker({ query, database });

    await userEvent.click(await screen.findByText("Custom Expression"));
    await findFocusedEditor();

    await typeText("Count + Count()");
    await waitForValidationDebounce();

    await pressKey("ArrowLeft", { times: 5 });
    expect(
      await screen.findByTestId("expression-helper-popover-structure"),
    ).toHaveTextContent("Count()");
    await waitForHelpTextExample();

    await pressKey("Home");
    await waitForValidationDebounce();
    expect(
      screen.queryByTestId("expression-helper-popover-structure"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: "Auto-format" }),
    );
    await waitFor(() => expect(getEditorValue()).toBe("[Count] + Count()"));
  });
});

describe("ExpressionWidget > entry points > offset", () => {
  // the sample database of the e2e tests supports offset(); without the
  // feature, no mode offers it and the negative assertions would prove nothing
  function createOffsetSetup() {
    const database = createSampleDatabase({
      features: [...COMMON_DATABASE_FEATURES, "window-functions/offset"],
    });
    const provider = createMetadataProvider({
      databaseId: database.id,
      metadata: createMockMetadata({ databases: [database] }),
    });
    const query = Lib.createTestQuery(provider, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    });
    return { query, database };
  }

  /**
   * Types a fragment of `Offset` that also matches other functions and
   * columns, and resolves with the labels of the completion list it opens.
   */
  async function typeOffsetFragment() {
    await findFocusedEditor();
    // the editor offers the functions that the database supports
    await act(() => fetchMock.callHistory.flush(true));
    await typeText("set");
    return waitForCompletions();
  }

  async function replaceFormula(formula: string) {
    await pressKey("Backspace", { times: getEditorValue().length });
    await typeText(formula);
    await pressKey("Tab");
    await waitForValidationDebounce();
  }

  it("should not suggest or accept offset() in a custom filter", async () => {
    setupFilterPicker(createOffsetSetup());
    await userEvent.click(await screen.findByText("Custom Expression"));

    const labels = await typeOffsetFragment();
    expect(labels).toContain("isEmpty");
    expect(labels).not.toContain("Offset");

    await replaceFormula("Offset([Total], -1) > 0");
    expect(
      await screen.findByText("OFFSET is not supported in custom filters"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-expression-query-editor"),
      ).not.toBeInTheDocument(),
    );
    expect(screen.getByText("Custom Expression")).toBeInTheDocument();
  });

  it("should not suggest or accept offset() in a custom column", async () => {
    setupExpressionStep(createOffsetSetup());
    await userEvent.click(screen.getByRole("img", { name: "add icon" }));

    const labels = await typeOffsetFragment();
    expect(labels).toContain("isEmpty");
    expect(labels).not.toContain("Offset");

    await replaceFormula("Offset([Total], -1)");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(
      await screen.findByText("OFFSET is not supported in custom columns"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Done" }),
    ).not.toBeInTheDocument();
  });

  it("should suggest and accept offset() in a custom aggregation once it has a name", async () => {
    setupAggregationPicker(createOffsetSetup());
    await userEvent.click(await screen.findByText("Custom Expression"));

    const labels = await typeOffsetFragment();
    expect(labels).toContain("isEmpty");
    expect(labels).toContain("Offset");

    await replaceFormula("Offset(Sum([Total]), -1)");
    const doneButton = screen.getByRole("button", { name: "Done" });
    expect(doneButton).toBeDisabled();
    expect(
      screen.queryByText(/OFFSET is not supported/),
    ).not.toBeInTheDocument();

    await userEvent.type(
      screen.getByTestId("expression-name"),
      "My expression",
    );
    expect(doneButton).toBeEnabled();
  });
});
