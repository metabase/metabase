import userEvent from "@testing-library/user-event";

import {
  parseRequestBody,
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import { typeFormula } from "metabase/querying/notebook/components/Notebook/tests/custom-filter-and-summary-setup";
import { renderPreviewNotebook } from "metabase/querying/notebook/components/Notebook/tests/preview-setup";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import {
  SAMPLE_METADATA,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { Dataset, DatasetQuery, TestFilterSpec } from "metabase-types/api";
import { createMockColumn, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import { FilterBarStep } from "./FilterBarStep";

registerVisualizations();

const QUANTITY_ABOVE_1: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "QUANTITY" },
    { type: "literal", value: 1 },
  ],
};

const TAX_ABOVE_5: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TAX" },
    { type: "literal", value: 5 },
  ],
};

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

const provider = createMetadataProvider({ metadata: SAMPLE_METADATA });

// Quantity > 1 AND (Tax > 5 OR Subtotal + Tax > 100)
const createQuery = () =>
  Lib.createTestQuery(provider, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          QUANTITY_ABOVE_1,
          {
            type: "operator",
            operator: "or",
            args: [TAX_ABOVE_5, SUBTOTAL_PLUS_TAX_ABOVE_100],
          },
        ],
      },
    ],
  });

// Extra = Subtotal + 1; Tax > 5 AND Extra > 100
const createCustomColumnQuery = () =>
  Lib.createTestQuery(provider, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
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
        ],
        filters: [
          TAX_ABOVE_5,
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "Extra" },
              { type: "literal", value: 100 },
            ],
          },
        ],
      },
    ],
  });

function isDatasetQuery(value: unknown): value is DatasetQuery {
  return isObject(value) && "database" in value;
}

/** One row with the columns of the preview query. Outcome columns are integers, as in SQLite. */
function createPreviewDataset(query: Lib.Query): Dataset {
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
}

function setup(query = createQuery()) {
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint((call) => {
    const body = parseRequestBody(call);
    return isDatasetQuery(body)
      ? createPreviewDataset(Lib.fromJsQuery(provider, body))
      : createMockDataset();
  });
  const { updateQuestion, changeHostQuery } = renderPreviewNotebook({
    query,
    FilterBarStep,
  });

  const getFilterNames = () => {
    const [question] = checkNotNull(updateQuestion.mock.lastCall);
    const query = question.query();
    return Lib.filters(query, 0).map(
      (filter) => Lib.displayInfo(query, 0, filter).displayName,
    );
  };

  return { updateQuestion, getFilterNames, changeHostQuery };
}

const getPills = () => screen.findAllByTestId("filter-pill");

const getStep = () => screen.getByTestId("step-filter-0-0");

const openFormulaPill = async () => {
  const pill = (await getPills()).find((pill) =>
    pill.textContent?.includes("100"),
  );
  await userEvent.click(checkNotNull(pill));
  const input = await within(getStep()).findByTestId(
    "custom-expression-query-editor",
  );
  await waitFor(() => expect(input).toHaveTextContent("[Subtotal] + [Tax]"));
  return input;
};

const openFromColumnList = async (columnName: string) => {
  const pill = (await getPills()).find((pill) =>
    pill.textContent?.includes(columnName),
  );
  await userEvent.click(within(checkNotNull(pill)).getByText(columnName));
  await userEvent.click(await screen.findByText("Custom expression"));
  const input = await within(getStep()).findByTestId(
    "custom-expression-query-editor",
  );
  await waitFor(() => expect(input).toHaveTextContent(`[${columnName}] >`));
  return input;
};

const removeColumnStep = () =>
  userEvent.click(
    within(screen.getByTestId("step-expression-0-0")).getByRole("img", {
      name: "Remove step",
    }),
  );

const clickButton = async (name: string) => {
  const button = await screen.findByRole("button", { name });
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
};

describe("FilterBarStep", () => {
  it("previews an edited filter of an OR group with the whole group, then applies it once", async () => {
    const { updateQuestion, getFilterNames } = setup();

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    await clickButton("Run");

    const preview = await within(getStep()).findByRole("grid", {
      name: "Preview",
    });
    await waitFor(() =>
      expect(
        within(preview)
          .getAllByTestId("header-cell")
          .map((cell) => cell.textContent),
      ).toEqual(
        expect.arrayContaining([
          "Quantity is greater than 1",
          "Tax is greater than 5 or Subtotal + Tax is greater than 75",
          "In result",
        ]),
      ),
    );
    expect(updateQuestion).not.toHaveBeenCalled();
    expect((await getPills()).map((pill) => pill.textContent)).toContain(
      "Subtotal + Tax is greater than 100",
    );

    await clickButton("Done");

    expect(updateQuestion).toHaveBeenCalledTimes(1);
    expect(getFilterNames()).toEqual([
      "Quantity is greater than 1",
      "Tax is greater than 5 or Subtotal + Tax is greater than 75",
    ]);
    expect(
      screen.queryByTestId("custom-expression-query-editor"),
    ).not.toBeInTheDocument();
  });

  it("opens a filter's formula from its column list and keeps the filter on Cancel", async () => {
    const { updateQuestion } = setup();

    const input = await openFromColumnList("Quantity");
    await typeFormula(input, "");
    await clickButton("Cancel");

    expect(
      screen.queryByTestId("custom-expression-query-editor"),
    ).not.toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
    expect(await getPills()).toHaveLength(3);
  });

  it("opens another filter's formula in place of an unchanged one", async () => {
    setup();

    await openFormulaPill();
    await openFromColumnList("Quantity");

    expect(
      screen.getByTestId("custom-expression-query-editor"),
    ).toHaveTextContent("[Quantity] > 1");
  });

  it("asks before a second click on the edited filter discards the changed formula", async () => {
    const { updateQuestion } = setup();

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    const pill = (await getPills()).find((pill) =>
      pill.textContent?.includes("100"),
    );
    await userEvent.click(checkNotNull(pill));
    await clickButton("Keep editing");
    expect(input).toHaveTextContent("[Subtotal] + [Tax] > 75");

    await userEvent.click(checkNotNull(pill));
    await clickButton("Discard changes");

    expect(
      screen.queryByTestId("custom-expression-query-editor"),
    ).not.toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it.each([
    { edited: "Extra", description: "the edited filter" },
    { edited: "Tax", description: "another filter" },
  ])(
    "asks before removing a custom column that $description uses",
    async ({ edited }) => {
      const { updateQuestion, getFilterNames } = setup(
        createCustomColumnQuery(),
      );

      const input = await openFromColumnList(edited);
      await typeFormula(input, `[${edited}] > 7`);
      await removeColumnStep();
      await clickButton("Keep editing");
      expect(input).toHaveTextContent(`[${edited}] > 7`);
      expect(updateQuestion).not.toHaveBeenCalled();

      await removeColumnStep();
      await clickButton("Discard changes");

      expect(
        screen.queryByTestId("custom-expression-query-editor"),
      ).not.toBeInTheDocument();
      expect(getFilterNames()).toEqual(["Tax is greater than 5"]);
      expect(await getPills()).toHaveLength(1);
    },
  );

  it("does not open over another step's changed formula that the user keeps", async () => {
    setup();
    await getPills();

    await userEvent.click(
      screen.getByRole("button", { name: "Custom column" }),
    );
    const columnInput = await screen.findByTestId(
      "custom-expression-query-editor",
    );
    await typeFormula(columnInput, "[Tax] * 2");
    const pill = (await getPills()).find((pill) =>
      pill.textContent?.includes("100"),
    );
    await userEvent.click(checkNotNull(pill));
    await clickButton("Keep editing");

    expect(
      within(getStep()).queryByTestId("custom-expression-query-editor"),
    ).not.toBeInTheDocument();
    expect(
      screen.getByTestId("custom-expression-query-editor"),
    ).toHaveTextContent("[Tax] * 2");
  });

  it("gives the focus back to the formula when the user keeps editing", async () => {
    setup();

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    await userEvent.click(
      screen.getByRole("button", { name: "Custom column" }),
    );
    await clickButton("Keep editing");

    await waitFor(() => expect(input).toHaveFocus());
  });

  it("applies the formula to its filter after a change elsewhere in the query", async () => {
    const { getFilterNames, changeHostQuery } = setup();

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    changeHostQuery((query) => Lib.limit(query, 0, 10));
    await clickButton("Run");
    await clickButton("Done");

    expect(getFilterNames()).toEqual([
      "Quantity is greater than 1",
      "Tax is greater than 5 or Subtotal + Tax is greater than 75",
    ]);
  });

  it("keeps the formula when its filter is gone", async () => {
    const { updateQuestion, changeHostQuery } = setup();

    const input = await openFormulaPill();
    await typeFormula(input, "[Subtotal] + [Tax] > 75");
    changeHostQuery((query) =>
      Lib.filters(query, 0).reduce(
        (query, filter) => Lib.removeClause(query, 0, filter),
        query,
      ),
    );
    await clickButton("Run");

    expect(
      await screen.findByText(/The filter that you're editing has changed/),
    ).toBeInTheDocument();
    expect(input).toHaveTextContent("[Subtotal] + [Tax] > 75");
    expect(updateQuestion).not.toHaveBeenCalled();
  });
});
