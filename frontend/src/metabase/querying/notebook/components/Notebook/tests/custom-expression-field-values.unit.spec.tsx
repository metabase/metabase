jest.unmock("@uiw/react-codemirror");

import { completionStatus } from "@codemirror/autocomplete";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupFieldSearchValuesEndpoint,
  setupFieldValuesEndpoint,
  setupUnauthorizedFieldValuesEndpoints,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import {
  clickCompletion,
  getEditorValue,
  getEditorView,
  pasteText,
  pressKey,
  setCursorPosition,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockFieldValues } from "metabase-types/api/mocks";
import { PEOPLE, PRODUCTS } from "metabase-types/api/mocks/presets";

import {
  getFilterStep,
  queryEditor,
  setup,
} from "./custom-filter-and-summary-setup";

registerVisualizations();

async function openNewCustomFilter() {
  await userEvent.click(within(getFilterStep()).getByLabelText("add icon"));
  await userEvent.click(await screen.findByText("Custom Expression"));
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

async function openNewCustomColumn() {
  await userEvent.click(screen.getByRole("button", { name: "Custom column" }));
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

async function openNewCustomSummary() {
  await userEvent.click(screen.getByRole("button", { name: "Summarize" }));
  await userEvent.click(await screen.findByText("Custom Expression"));
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

/** Pastes a formula and puts the cursor at its `|`. */
async function pasteFormula(formula: string) {
  await pasteText(formula.replace("|", ""));
  await setCursorPosition(formula.indexOf("|"));
}

function setupCategoryValues() {
  setupFieldValuesEndpoint(
    createMockFieldValues({
      field_id: PRODUCTS.CATEGORY,
      values: [["Doohickey"], ["Gadget"], [null], ["Gizmo"], ["Widget"]],
    }),
  );
}

function setupOrdersWithCategoryValues() {
  setup({ query: Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY) });
  setupCategoryValues();
}

function getRequestCount(path: string) {
  return fetchMock.callHistory
    .calls()
    .filter((call) => new URL(call.url).pathname === path).length;
}

describe("Notebook > custom filter editor > field values", () => {
  it("should offer cached values of the compared column and insert the picked one", async () => {
    setup();
    setupCategoryValues();
    await openNewCustomFilter();

    await typeText('[Product → Category] = "');
    expect(await waitForCompletions()).toEqual([
      "Doohickey",
      "Gadget",
      "Gizmo",
      "Widget",
    ]);
    expect(screen.getByText("Values of Category")).toBeInTheDocument();

    await typeText("Gi");
    expect(await waitForCompletions()).toEqual(["Gizmo"]);
    await pressKey("Enter");

    expect(getEditorValue()).toBe('[Product → Category] = "Gizmo"');
    expect(getRequestCount(`/api/field/${PRODUCTS.CATEGORY}/values`)).toBe(1);
  });

  it("should offer the values when the cursor moves into the empty quotes of a comparison", async () => {
    setup();
    setupCategoryValues();
    await openNewCustomFilter();

    await pasteFormula('[Product → Category] = "|"');
    expect(await waitForCompletions()).toContain("Gizmo");
  });

  it("should offer values for a typed word and quote the picked one", async () => {
    setup();
    setupCategoryValues();
    await openNewCustomFilter();

    await typeText("[Product → Category] = gi");
    expect(await waitForCompletions()).toContain("Gizmo");
    await clickCompletion("Gizmo");

    expect(getEditorValue()).toBe('[Product → Category] = "Gizmo"');
  });

  it("should search a searchable column only after a prefix is typed, and show at most 20 values with the ones that start with it first", async () => {
    setup();
    const containingCities = Array.from(
      { length: 22 },
      (_, index) => `Big Sandy ${index + 1}`,
    );
    setupFieldSearchValuesEndpoint(PEOPLE.CITY, PEOPLE.CITY, "Sa", [
      // a database can match "Sa" ignoring accents
      ["São Paulo"],
      ...containingCities.map((city): [string] => [city]),
      ["San Diego"],
      ["Santa Fe"],
    ]);
    const searchPath = `/api/field/${PEOPLE.CITY}/search/${PEOPLE.CITY}`;
    await openNewCustomFilter();

    await typeText('contains([User → City], "');
    expect(getRequestCount(searchPath)).toBe(0);

    await typeText("Sa");
    expect(await waitForCompletions()).toEqual([
      "San Diego",
      "Santa Fe",
      "São Paulo",
      ...containingCities.slice(0, 17),
    ]);
    expect(getRequestCount(searchPath)).toBe(1);
  });

  it("should close the values with Escape, keep the editor open, and show only the values of the column that the formula compares", async () => {
    setup();
    setupCategoryValues();
    setupFieldValuesEndpoint(
      createMockFieldValues({
        field_id: PEOPLE.SOURCE,
        values: [["Affiliate"], ["Facebook"]],
      }),
    );
    await openNewCustomFilter();
    await typeText('[Product → Category] = "');
    await waitForCompletions();

    await pressKey("Escape");
    expect(completionStatus(getEditorView().state)).toBeNull();
    expect(queryEditor()).toBeInTheDocument();

    await setCursorPosition(getEditorValue().length);
    await typeText(' or [User → Source] = "');
    expect(await waitForCompletions()).toEqual(["Affiliate", "Facebook"]);
  });

  it("should keep the other suggestions when values fail to load", async () => {
    setup();
    setupUnauthorizedFieldValuesEndpoints(PRODUCTS.CATEGORY);
    await openNewCustomFilter();

    await typeText("[Product → Category] = lo");

    expect(await waitForCompletions()).toContain("lower");
    expect(getRequestCount(`/api/field/${PRODUCTS.CATEGORY}/values`)).toBe(1);
  });
});

describe("Notebook > custom column and summary editors > field values", () => {
  it("should offer the values of the column that a custom column compares when the cursor moves into its empty quotes, close them on Escape until the cursor moves back, and insert the picked one between them", async () => {
    setupOrdersWithCategoryValues();
    await openNewCustomColumn();

    await pasteFormula("case([Product → Category] = '|', 1, 0)");
    const categories = ["Doohickey", "Gadget", "Gizmo", "Widget"];
    expect(await waitForCompletions()).toEqual(categories);
    expect(screen.getByText("Values of Category")).toBeInTheDocument();

    await pressKey("Escape");
    expect(completionStatus(getEditorView().state)).toBeNull();
    expect(getEditorView().contentDOM).toHaveFocus();

    await pressKey("ArrowRight");
    expect(completionStatus(getEditorView().state)).toBeNull();
    await pressKey("ArrowLeft");
    expect(await waitForCompletions()).toEqual(categories);

    await typeText("Gi");
    expect(await waitForCompletions()).toEqual(["Gizmo"]);
    await pressKey("Enter");

    expect(getEditorValue()).toBe("case([Product → Category] = 'Gizmo', 1, 0)");
  });

  it("should offer the values of the column that a custom summary compares when the cursor moves into its empty quotes, and insert the picked one between them", async () => {
    setupOrdersWithCategoryValues();
    await openNewCustomSummary();

    await pasteFormula('CountIf([Product → Category] = "|")');
    expect(await waitForCompletions()).toContain("Widget");
    await clickCompletion("Widget");

    expect(getEditorValue()).toBe('CountIf([Product → Category] = "Widget")');
  });

  it("should open the values when the keyboard moves the cursor into empty quotes on the same line, but not from another line", async () => {
    setupOrdersWithCategoryValues();
    await openNewCustomColumn();

    // the cursor moves from the end of the last line into the quotes on the second line
    await pasteFormula("case(\n  [Product → Category] = '|',\n  1,\n  0\n)");
    expect(completionStatus(getEditorView().state)).toBeNull();

    await pressKey("ArrowRight");
    await pressKey("ArrowLeft");
    expect(await waitForCompletions()).toContain("Gizmo");
  });

  it("should not open the values when the cursor moves into empty quotes that the formula doesn't compare to a column", async () => {
    setupOrdersWithCategoryValues();
    await openNewCustomColumn();

    await pasteFormula("case([Product → Category] = 'Gizmo', '|', 'Other')");

    expect(completionStatus(getEditorView().state)).toBeNull();
    expect(getRequestCount(`/api/field/${PRODUCTS.CATEGORY}/values`)).toBe(0);
  });
});
