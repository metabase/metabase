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
  pressKey,
  setCursorPosition,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { registerVisualizations } from "metabase/visualizations/register";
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

function setupCategoryValues() {
  setupFieldValuesEndpoint(
    createMockFieldValues({
      field_id: PRODUCTS.CATEGORY,
      values: [["Doohickey"], ["Gadget"], ["Gizmo"], ["Widget"]],
    }),
  );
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
    await waitFor(() =>
      expect(waitForCompletions()).resolves.toEqual(["Gizmo"]),
    );
    await pressKey("Enter");

    expect(getEditorValue()).toBe('[Product → Category] = "Gizmo"');
    expect(getRequestCount(`/api/field/${PRODUCTS.CATEGORY}/values`)).toBe(1);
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

  it("should search a searchable column only after a prefix is typed, and show the values that start with it first", async () => {
    setup();
    setupFieldSearchValuesEndpoint(PEOPLE.CITY, PEOPLE.CITY, "Sa", [
      ["Big Sandy"],
      ["San Diego"],
      ["Santa Fe"],
    ]);
    const searchPath = `/api/field/${PEOPLE.CITY}/search/${PEOPLE.CITY}`;
    await openNewCustomFilter();

    await typeText('contains([User → City], "');
    expect(getRequestCount(searchPath)).toBe(0);

    await typeText("Sa");
    await waitFor(() =>
      expect(waitForCompletions()).resolves.toEqual([
        "San Diego",
        "Santa Fe",
        "Big Sandy",
      ]),
    );
    expect(getRequestCount(searchPath)).toBe(1);
  });

  it("should show only the values of the column that the formula compares", async () => {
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
    await setCursorPosition(getEditorValue().length);
    await typeText(' or [User → Source] = "');

    await waitFor(() =>
      expect(waitForCompletions()).resolves.toEqual(["Affiliate", "Facebook"]),
    );
  });

  it("should offer no values when they fail to load", async () => {
    setup();
    setupUnauthorizedFieldValuesEndpoints(PRODUCTS.CATEGORY);
    await openNewCustomFilter();

    await typeText('[Product → Category] = "');

    await waitFor(() =>
      expect(getRequestCount(`/api/field/${PRODUCTS.CATEGORY}/values`)).toBe(1),
    );
    await waitFor(() =>
      expect(completionStatus(getEditorView().state)).toBeNull(),
    );
  });

  it("should close the values with Escape and keep the editor open", async () => {
    setup();
    setupCategoryValues();
    await openNewCustomFilter();
    await typeText('[Product → Category] = "');
    await waitForCompletions();

    await pressKey("Escape");

    expect(completionStatus(getEditorView().state)).toBeNull();
    expect(queryEditor()).toBeInTheDocument();
  });
});
