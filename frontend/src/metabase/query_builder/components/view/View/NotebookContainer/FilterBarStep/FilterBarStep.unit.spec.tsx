import userEvent from "@testing-library/user-event";

import {
  focusBar,
  getEditor,
  getPillTexts,
  pickColumnAndOperator,
  typeText,
} from "__support__/filter-bar";
import {
  parseRequestBody,
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import {
  askAi,
  setup as setupNotebook,
  typeFormula,
} from "metabase/querying/notebook/components/Notebook/tests/custom-filter-and-summary-setup";
import {
  getPreviewHeaders,
  renderPreviewNotebook,
} from "metabase/querying/notebook/components/Notebook/tests/preview-setup";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Dataset,
  DatasetQuery,
  TestFilterSpec,
  TestStageSpec,
} from "metabase-types/api";
import { createMockColumn, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import { FilterBarStep } from "./FilterBarStep";

registerVisualizations();

const EDITOR_TEST_ID = "custom-expression-query-editor";

const above = (name: string, value: number): TestFilterSpec => ({
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name },
    { type: "literal", value },
  ],
});

const TAX_ABOVE_5 = above("TAX", 5);

const SUBTOTAL_PLUS_TAX_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    {
      type: "operator",
      operator: "+",
      args: [
        { type: "column", name: "SUBTOTAL" },
        { type: "column", name: "TAX" },
      ],
    },
    { type: "literal", value: 100 },
  ],
};

const EXTRA_COLUMN: TestStageSpec["expressions"] = [
  {
    name: "Extra",
    value: {
      type: "operator",
      operator: "+",
      args: [
        { type: "column", name: "SUBTOTAL" },
        { type: "literal", value: 1 },
      ],
    },
  },
];

const createQuery = (stage: TestStageSpec, ...laterStages: TestStageSpec[]) =>
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      { source: { type: "table", id: ORDERS_ID }, ...stage },
      ...laterStages,
    ],
  });

// Quantity > 1 AND (Tax > 5 OR Subtotal + Tax > 100)
const createOrGroupQuery = () =>
  createQuery({
    filters: [
      above("QUANTITY", 1),
      {
        type: "operator",
        operator: "or",
        args: [TAX_ABOVE_5, SUBTOTAL_PLUS_TAX_ABOVE_100],
      },
    ],
  });

const getFilterNames = (query: Lib.Query) =>
  Lib.filters(query, 0).map(
    (filter) => Lib.displayInfo(query, 0, filter).displayName,
  );

const isDatasetQuery = (value: unknown): value is DatasetQuery =>
  isObject(value) && "database" in value;

/** One row with the columns of the preview query. Outcome columns are integers, as in SQLite. */
const createPreviewDataset = (query: Lib.Query): Dataset => {
  const columns = Lib.returnedColumns(query, 0);
  const cols = columns.map((column) => {
    const { name, displayName, isCalculated } = Lib.displayInfo(
      query,
      0,
      column,
    );
    const ref = Lib.legacyRef(query, 0, column);
    return createMockColumn({
      id: ref[0] === "field" && typeof ref[1] === "number" ? ref[1] : undefined,
      name,
      display_name: displayName,
      base_type: isCalculated ? "type/Integer" : "type/Float",
      field_ref: isCalculated ? ["expression", name] : ref,
      source: "fields",
    });
  });
  const rows = [columns.map((_, index) => index + 1)];
  return createMockDataset({ data: { cols, rows } });
};

const setup = (query: Lib.Query) => {
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint((call) => {
    const body = parseRequestBody(call);
    return isDatasetQuery(body)
      ? createPreviewDataset(Lib.fromJsQuery(SAMPLE_PROVIDER, body))
      : createMockDataset();
  });
  const { updateQuestion, changeHostQuery } = renderPreviewNotebook({
    query,
    FilterBarStep,
  });

  const getUpdatedQuery = () =>
    checkNotNull(updateQuestion.mock.lastCall)[0].query();

  return { updateQuestion, getUpdatedQuery, changeHostQuery };
};

const findPill = async (text: string) => {
  const pills = await screen.findAllByTestId("filter-pill");
  return checkNotNull(pills.find((pill) => pill.textContent?.includes(text)));
};

const findFormula = async (formula: string) => {
  const input = await within(
    screen.getByTestId("step-filter-0-0"),
  ).findByTestId(EDITOR_TEST_ID);
  await waitFor(() => expect(input).toHaveTextContent(formula));
  return input;
};

const openFormulaPill = async () => {
  await userEvent.click(await findPill("Subtotal + Tax"));
  return findFormula("[Subtotal] + [Tax] > 100");
};

const pickCustomExpression = async (columnName: string) => {
  const pill = await findPill(columnName);
  await userEvent.click(within(pill).getByText(columnName));
  await userEvent.click(await screen.findByText("Custom expression"));
};

const openFromColumnList = async (columnName: string) => {
  await pickCustomExpression(columnName);
  return findFormula(`[${columnName}] >`);
};

const clickButton = async (name: string) => {
  const button = await screen.findByRole("button", { name });
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
};

const runAndApply = async () => {
  await clickButton("Run");
  await clickButton("Done");
};

const removeColumnStep = () =>
  userEvent.click(
    within(screen.getByTestId("step-expression-0-0")).getByRole("img", {
      name: "Remove step",
    }),
  );

describe("FilterBarStep", () => {
  it("previews a formula together with its OR group, then applies it once", async () => {
    const { updateQuestion, getUpdatedQuery } = setup(createOrGroupQuery());

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    await clickButton("Run");

    await waitFor(async () =>
      expect(await getPreviewHeaders()).toEqual(
        expect.arrayContaining([
          "Quantity is greater than 1",
          "Tax is greater than 5 or Subtotal + Tax is greater than 75",
        ]),
      ),
    );
    expect(updateQuestion).not.toHaveBeenCalled();

    await clickButton("Done");

    expect(updateQuestion).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery())).toEqual([
      "Quantity is greater than 1",
      "Tax is greater than 5 or Subtotal + Tax is greater than 75",
    ]);
    expect(screen.queryByTestId(EDITOR_TEST_ID)).not.toBeInTheDocument();
  });

  const typeOr = async () => {
    await focusBar();
    await userEvent.keyboard("{End}");
    await typeText("or");
    await userEvent.click(await screen.findByRole("option", { name: "OR" }));
  };

  const addFormulaAfterTypedOr = async () => {
    await typeOr();
    await userEvent.click(await screen.findByText("Custom expression"));
  };

  it("keeps a typed OR while the user discards the formula of another step", async () => {
    const { getUpdatedQuery } = setup(createQuery({ filters: [TAX_ABOVE_5] }));
    await findPill("Tax");
    await clickButton("Custom column");
    await typeFormula(await screen.findByTestId(EDITOR_TEST_ID), "[Tax] * 2");

    await addFormulaAfterTypedOr();
    await clickButton("Discard changes");
    await typeFormula(await findFormula(""), "[Subtotal] + [Tax] > 75");
    await runAndApply();

    expect(getFilterNames(getUpdatedQuery())).toEqual([
      "Tax is greater than 5 or Subtotal + Tax is greater than 75",
    ]);
  });

  it("tracks a new custom expression", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    setup(createQuery({ filters: [TAX_ABOVE_5] }));
    await findPill("Tax");

    await addFormulaAfterTypedOr();
    await typeFormula(await findFormula(""), "[Subtotal] + [Tax] > 75");
    await runAndApply();

    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "filter_bar_custom_expression_created",
      triggered_from: "notebook",
    });
  });

  it("removes a typed OR when the user cancels the new filter", async () => {
    setup(createQuery({ filters: [TAX_ABOVE_5] }));
    await findPill("Tax");

    await addFormulaAfterTypedOr();
    await findFormula("");
    expect(getEditor()).toHaveTextContent(/^Tax>5or$/);
    await clickButton("Cancel");

    expect(getEditor()).toHaveTextContent(/^Tax>5$/);
  });

  it("keeps the filter on Cancel", async () => {
    const { updateQuestion } = setup(createOrGroupQuery());

    await typeFormula(await openFromColumnList("Quantity"), "");
    await clickButton("Cancel");

    expect(screen.queryByTestId(EDITOR_TEST_ID)).not.toBeInTheDocument();
    expect(getPillTexts()).toHaveLength(3);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("asks before the formula of another filter replaces a changed one", async () => {
    setup(createOrGroupQuery());

    await openFromColumnList("Quantity");
    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    await pickCustomExpression("Quantity");
    await clickButton("Keep editing");
    expect(input).toHaveTextContent("[Subtotal] + [Tax] > 75");

    await pickCustomExpression("Quantity");
    await clickButton("Discard changes");
    expect(await findFormula("[Quantity] > 1")).toBeInTheDocument();
  });

  it("asks before the picker of another filter replaces a changed formula", async () => {
    setup(createQuery({ filters: [TAX_ABOVE_5] }));
    const pickLatitude = async () => {
      await focusBar();
      await typeText("latitude");
      await userEvent.click(
        await screen.findByRole("option", { name: /Latitude$/ }),
      );
    };

    const input = await openFromColumnList("Tax");
    await typeFormula(input, "[Tax] > 7");
    await pickLatitude();
    await clickButton("Keep editing");
    expect(input).toHaveTextContent("[Tax] > 7");

    await pickLatitude();
    await clickButton("Discard changes");
    expect(
      await screen.findByTestId("coordinate-filter-picker"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId(EDITOR_TEST_ID)).not.toBeInTheDocument();
  });

  it("keeps a changed formula when the user returns to it from a date picker", async () => {
    const { getUpdatedQuery } = setup(createQuery({ filters: [TAX_ABOVE_5] }));

    const input = await openFromColumnList("Tax");
    await typeFormula(input, "[Tax] > 7");
    await focusBar();
    await pickColumnAndOperator("Created At", "Fixed date range…");
    expect(await screen.findByRole("tab", { name: "Before" })).toBeVisible();
    await userEvent.click(input);

    expect(
      screen.queryByRole("tab", { name: "Before" }),
    ).not.toBeInTheDocument();
    expect(input).toBeInTheDocument();
    expect(input).toHaveTextContent("[Tax] > 7");
    await runAndApply();
    expect(getFilterNames(getUpdatedQuery())).toEqual([
      "Tax is greater than 7",
    ]);
  });

  it("does not open over a changed formula of another step that the user keeps", async () => {
    setup(createOrGroupQuery());
    await findPill("Subtotal + Tax");

    await clickButton("Custom column");
    const columnInput = await screen.findByTestId(EDITOR_TEST_ID);
    await typeFormula(columnInput, "[Tax] * 2");
    await userEvent.click(await findPill("Subtotal + Tax"));
    await clickButton("Keep editing");

    expect(screen.getByTestId(EDITOR_TEST_ID)).toBe(columnInput);
    expect(columnInput).toHaveTextContent("[Tax] * 2");

    await typeOr();
    expect(getEditor()).toHaveTextContent(/or$/);
    await userEvent.click(columnInput);
    expect(getEditor()).not.toHaveTextContent(/or$/);
  });

  it.each([
    { operator: "=" as const, formula: "in([Quantity], 1, 2)" },
    { operator: "!=" as const, formula: "notIn([Quantity], 1, 2)" },
  ])(
    "opens a stored $operator filter with several values as one formula",
    async ({ operator, formula }) => {
      setup(
        createQuery({
          filters: [
            {
              type: "operator",
              operator,
              args: [
                { type: "column", name: "QUANTITY" },
                { type: "literal", value: 1 },
                { type: "literal", value: 2 },
              ],
            },
          ],
        }),
      );

      await pickCustomExpression("Quantity");

      expect(await findFormula(formula)).toBeInTheDocument();
    },
  );

  it("keeps the formula when the limit of a later stage changes", async () => {
    const { getUpdatedQuery, changeHostQuery } = setup(
      createQuery(
        { filters: [TAX_ABOVE_5] },
        { aggregations: [{ type: "operator", operator: "count" }], limit: 10 },
      ),
    );

    await typeFormula(await openFromColumnList("Tax"), "[Tax] > 7");
    changeHostQuery((query) => Lib.limit(query, 1, 20));
    await runAndApply();

    const query = getUpdatedQuery();
    expect(getFilterNames(query)).toEqual(["Tax is greater than 7"]);
    expect(Lib.currentLimit(query, 0)).toBeNull();
    expect(Lib.currentLimit(query, 1)).toBe(20);
  });

  it.each([
    { editedColumn: "Extra", filters: [TAX_ABOVE_5, above("Extra", 100)] },
    { editedColumn: "Tax", filters: [TAX_ABOVE_5, above("Extra", 100)] },
    {
      editedColumn: "Tax",
      filters: [above("Extra", 100), above("Extra", 100), TAX_ABOVE_5],
    },
  ])(
    "asks before the removal of a custom column changes the filters around a changed $editedColumn formula",
    async ({ editedColumn, filters }) => {
      const { updateQuestion, getUpdatedQuery } = setup(
        createQuery({ expressions: EXTRA_COLUMN, filters }),
      );

      const input = await openFromColumnList(editedColumn);
      await typeFormula(input, `[${editedColumn}] > 7`);
      await removeColumnStep();
      await clickButton("Keep editing");
      expect(input).toHaveTextContent(`[${editedColumn}] > 7`);
      expect(updateQuestion).not.toHaveBeenCalled();

      await removeColumnStep();
      await clickButton("Discard changes");

      expect(screen.queryByTestId(EDITOR_TEST_ID)).not.toBeInTheDocument();
      expect(getFilterNames(getUpdatedQuery())).toEqual([
        "Tax is greater than 5",
      ]);
      expect(getPillTexts()).toEqual(["Tax>5"]);
    },
  );

  it.each(["Remove filter", "Clear all filters"])(
    "keeps the changed formula after %s, and does not apply it",
    async (name) => {
      const { updateQuestion, getUpdatedQuery } = setup(
        createQuery({ filters: [TAX_ABOVE_5] }),
      );

      const input = await openFromColumnList("Tax");
      await typeFormula(input, "[Tax] > 7");
      await clickButton("Run");
      await clickButton(name);
      await clickButton("Done");
      const error = /The filters in the bar have changed/;
      expect(await screen.findByText(error)).toBeInTheDocument();

      await typeFormula(input, "[Tax] > 8");
      expect(screen.queryByText(error)).not.toBeInTheDocument();
      await clickButton("Run");
      expect(await screen.findByText(error)).toBeInTheDocument();
      expect(input).toHaveTextContent("[Tax] > 8");
      expect(updateQuestion).toHaveBeenCalledTimes(1);
      expect(getFilterNames(getUpdatedQuery())).toEqual([]);
    },
  );

  it("applies the formula together with an edit of another filter in the bar", async () => {
    const { getUpdatedQuery } = setup(createOrGroupQuery());

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    await focusBar();
    await pickColumnAndOperator("Total", "greater than");
    await typeText("3");
    await userEvent.click(input);
    expect(getFilterNames(getUpdatedQuery())).toContain(
      "Total is greater than 3",
    );
    await runAndApply();

    expect(getFilterNames(getUpdatedQuery())).toEqual([
      "Total is greater than 3",
      "Quantity is greater than 1",
      "Tax is greater than 5 or Subtotal + Tax is greater than 75",
    ]);
  });

  it("removes a filter from the group of an open formula", async () => {
    const { getUpdatedQuery } = setup(createOrGroupQuery());

    const input = await openFormulaPill();
    const taxPill = await findPill("Tax>5");
    await userEvent.click(within(taxPill).getByLabelText("Remove filter"));
    await waitFor(() => expect(getEditor()).toHaveFocus());
    await userEvent.click(input);

    expect(getFilterNames(getUpdatedQuery())).toEqual([
      "Quantity is greater than 1",
      "Subtotal + Tax is greater than 100",
    ]);
  });

  it("shows the error of the bar while a formula is open", async () => {
    setup(createQuery({ filters: [TAX_ABOVE_5] }));

    const input = await openFromColumnList("Tax");
    await focusBar();
    await typeText(")");
    await userEvent.click(input);

    expect(
      await screen.findByText("Unexpected closing parenthesis"),
    ).toBeInTheDocument();
  });

  it("shows the filter error when the bar cannot preview an AI answer", async () => {
    const { answerAi } = setupNotebook({
      hasAi: true,
      FilterBarStep,
      query: createOrGroupQuery(),
    });
    await openFormulaPill();
    await focusBar();
    await typeText(")");
    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await askAi("tax above five");
    await answerAi({ status: "generated", expression: "[Tax] > 5" });

    expect(
      await screen.findByText(/The filters in the bar have changed/),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/The question changed while AI/),
    ).not.toBeInTheDocument();
  });
});
