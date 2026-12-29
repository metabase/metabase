jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";

import { act, screen, waitFor, within } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import * as FormulaEditor from "metabase/querying/components/FormulaEditor";
import {
  clickCompletion,
  getEditorValue,
  getEditorView,
  pasteText,
  pressKey,
  selectRange,
  setCursorPosition,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestExpressionSpec } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  askAi,
  createQuery,
  getSummarizeStep,
  openNewClause,
  queryEditor,
  run,
  setup as setupNotebook,
} from "./custom-filter-and-summary-setup";

registerVisualizations();

const DISCOUNT_CASE = `CASE WHEN discount IS NULL THEN 'No discount applied'
    WHEN discount >= 10 THEN 'Discount of ten dollars or more'
    ELSE 'Discount under ten dollars' END`;

const DOUBLE_TAX: TestExpressionSpec = {
  type: "operator",
  operator: "*",
  args: [
    { type: "column", name: "TAX" },
    { type: "literal", value: 2 },
  ],
};

function createOrdersQuery({ hasColumns = false } = {}) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: hasColumns
          ? [
              { name: "Double tax", value: DOUBLE_TAX },
              {
                name: "Dependent",
                value: {
                  type: "operator",
                  operator: "+",
                  args: [
                    { type: "column", name: "Double tax" },
                    { type: "literal", value: 1 },
                  ],
                },
              },
            ]
          : [],
      },
    ],
  });
}

function setup({
  query = createOrdersQuery(),
  hasAi = false,
}: {
  query?: Lib.Query;
  hasAi?: boolean;
} = {}) {
  const trackSimpleEvent = jest
    .spyOn(Analytics, "trackSimpleEvent")
    .mockClear();
  const notebook = setupNotebook({ query, hasAi, hasSidePanel: true });

  function getEvents(...names: string[]) {
    return trackSimpleEvent.mock.calls
      .map(([event]) => event)
      .filter(({ event }) => names.length === 0 || names.includes(event));
  }

  return { ...notebook, getEvents };
}

const customColumnEvent = (event: string, fields = {}) => ({
  event,
  triggered_from: "notebook_custom_column",
  ...fields,
});

const aiEvent = (event_detail: string, result: string) =>
  customColumnEvent("custom_expression_ai_generation_completed", {
    event_detail,
    result,
    duration_ms: expect.any(Number),
  });

async function openNewColumn() {
  await userEvent.click(screen.getByRole("button", { name: "Custom column" }));
  await screen.findByTestId("expression-editor");
}

async function openNewColumnCode() {
  await openNewColumn();
  await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
}

async function openColumn(name: string, formula: string) {
  await userEvent.click(screen.getByText(name));
  await waitFor(() => expect(getEditorValue()).toBe(formula));
}

async function clickButton(name: string | RegExp) {
  await userEvent.click(await screen.findByRole("button", { name }));
}

async function clickDone() {
  await clickButton("Done");
  await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
}

/** Runs the formula, when it still has to run, and applies it. */
async function finish() {
  if (screen.queryByRole("button", { name: "Run" }) !== null) {
    await run();
  }
  await clickDone();
}

async function selectAll() {
  await selectRange(0, getEditorValue().length);
}

/** Inserts the snippet from the list of expressions and fills in its two columns. */
async function insertProductSnippet() {
  await clickButton("Open list of expressions");
  const panel = screen.getByRole("complementary", {
    name: "List of expressions",
  });
  await userEvent.click(within(panel).getByRole("radio", { name: "Snippets" }));
  await userEvent.click(
    within(panel).getByRole("button", { name: /^Multiply two columns/ }),
  );
  await pasteText("[Total]");
  await pressKey("Tab");
  await pasteText("[Discount]");
}

async function clickMode(name: "Ask AI" | "Write an expression") {
  await userEvent.click(await screen.findByRole("radio", { name }));
}

async function replaceFormula(formula: string) {
  await act(async () => {
    const view = getEditorView();
    view.dispatch({
      changes: { from: 0, to: view.state.doc.length, insert: formula },
    });
  });
}

async function rename(name: string, nextName: string) {
  await userEvent.dblClick(screen.getByText(name));
  const input = screen.getByRole("textbox", { name: `Rename ${name}` });
  await userEvent.clear(input);
  await userEvent.type(input, `${nextName}{Enter}`);
}

/** Holds the updates that change a name until the test calls `release`. */
function holdNameUpdates() {
  const { renameDependentFormulas } = FormulaEditor;
  const hold = defer<void>();
  const spy = jest
    .spyOn(FormulaEditor, "renameDependentFormulas")
    .mockImplementation(async (...args) => {
      await hold.promise;
      return renameDependentFormulas(...args);
    });

  async function waitForUpdates(count: number) {
    await waitFor(() => expect(spy).toHaveBeenCalledTimes(count));
  }

  async function release() {
    await act(async () => {
      hold.resolve();
      await Promise.all(spy.mock.results.map(({ value }) => value));
    });
  }

  return { waitForUpdates, release };
}

describe("Notebook > custom expression analytics", () => {
  describe("editor usage", () => {
    it("tracks a new column when the editor opens and on Done, but not on Run", async () => {
      const { getEvents } = setup();
      const openedEvent = customColumnEvent("custom_expression_editor_opened", {
        event_detail: "new",
      });

      await openNewColumnCode();
      await pasteText("[Tax] * 2");
      await run();
      expect(getEvents()).toEqual([openedEvent]);

      await clickDone();
      expect(getEvents()).toEqual([
        openedEvent,
        customColumnEvent("custom_expression_applied", {
          event_detail: "manual",
        }),
      ]);
    });

    it("tracks an edited column on Done only when its formula changes", async () => {
      const { getEvents } = setup({
        query: createOrdersQuery({ hasColumns: true }),
      });
      const openedEvent = customColumnEvent("custom_expression_editor_opened", {
        event_detail: "edit",
      });

      await openColumn("Double tax", "[Tax] * 2");
      await clickDone();
      expect(getEvents()).toEqual([openedEvent]);

      await openColumn("Double tax", "[Tax] * 2");
      await replaceFormula("[Tax] * 3");
      await run();
      await clickDone();
      expect(getEvents()).toEqual([
        openedEvent,
        openedEvent,
        customColumnEvent("custom_expression_applied", {
          event_detail: "manual",
        }),
      ]);
    });

    it.each([
      {
        location: "notebook_filter",
        step: "Filter",
        formula: "[Tax] + [Total] > 5",
      },
      {
        location: "notebook_summary",
        step: "Summarize",
        formula: "Sum([Tax]) * 2",
      },
    ])(
      "tracks a new clause of $location",
      async ({ location, step, formula }) => {
        const { getEvents } = setup();

        await clickButton(step);
        await userEvent.click(await screen.findByText("Custom Expression"));
        await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
        await pasteText(formula);
        await run();
        await clickDone();

        expect(getEvents()).toEqual([
          {
            event: "custom_expression_editor_opened",
            triggered_from: location,
            event_detail: "new",
          },
          {
            event: "custom_expression_applied",
            triggered_from: location,
            event_detail: "manual",
          },
        ]);
      },
    );

    it("tracks discarded changes after the user confirms", async () => {
      const { getEvents } = setup();
      await openNewColumnCode();
      await pasteText("[Tax] * 2");

      await pressKey("Escape");
      await clickButton("Keep editing");
      expect(getEvents("custom_expression_changes_discarded")).toEqual([]);

      await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
      await pressKey("Escape");
      await clickButton("Discard changes");
      expect(getEvents("custom_expression_changes_discarded")).toEqual([
        customColumnEvent("custom_expression_changes_discarded", {
          event_detail: "new",
        }),
      ]);
    });

    it("does not track discarded changes when the user confirms Remove for the edited column and its dependents", async () => {
      const { getEvents } = setup({
        query: createOrdersQuery({ hasColumns: true }),
      });
      await openColumn("Double tax", "[Tax] * 2");
      await replaceFormula("[Tax] * 3");

      await clickButton("Remove Double tax");
      await clickButton("Remove");

      await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
      expect(getEvents("custom_expression_changes_discarded")).toEqual([]);
    });

    it("tracks a new name of a draft and of an existing column", async () => {
      const { getEvents } = setup({
        query: createOrdersQuery({ hasColumns: true }),
      });

      await rename("Dependent", "Renamed");
      await screen.findByRole("group", { name: "Renamed" });
      await clickButton("Add a custom column");
      await rename("Untitled", "My column");

      expect(getEvents("custom_expression_renamed")).toEqual([
        customColumnEvent("custom_expression_renamed", {
          event_detail: "existing",
        }),
        customColumnEvent("custom_expression_renamed", { event_detail: "new" }),
      ]);
    });

    it("tracks a new name of a draft and of an existing summary", async () => {
      const { getEvents } = setup({ query: createQuery() });
      const renamedEvent = (event_detail: string) => ({
        event: "custom_expression_renamed",
        triggered_from: "notebook_summary",
        event_detail,
      });

      await rename("Average order", "Order average");
      await screen.findByRole("group", { name: "Order average" });
      await openNewClause(getSummarizeStep());
      await rename("New summary", "My summary");

      expect(getEvents("custom_expression_renamed")).toEqual([
        renamedEvent("existing"),
        renamedEvent("new"),
      ]);
    });

    it("does not track a rename that keeps the name", async () => {
      const { getEvents } = setup({
        query: createOrdersQuery({ hasColumns: true }),
      });

      await rename("Dependent", "Dependent");

      expect(getEvents("custom_expression_renamed")).toEqual([]);
    });
  });

  describe("dropped updates", () => {
    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("does not track Done when the question changes before the formula applies", async () => {
      const { getEvents, changeHostQuery, onUpdateQuestion } = setup({
        query: Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              expressions: [{ name: "Tax * 2", value: DOUBLE_TAX }],
            },
          ],
        }),
      });
      const { waitForUpdates, release } = holdNameUpdates();

      await openColumn("Tax * 2", "[Tax] * 2");
      await replaceFormula("[Tax] * 3");
      await run();
      await clickButton("Done");
      await waitForUpdates(1);
      changeHostQuery((query) => Lib.limit(query, 0, 10));
      await release();

      await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
      expect(onUpdateQuestion).not.toHaveBeenCalled();
      expect(getEvents("custom_expression_applied")).toEqual([]);
    });

    it.each([
      {
        clause: "column",
        name: "Dependent",
        query: createOrdersQuery({ hasColumns: true }),
      },
      { clause: "summary", name: "Average order", query: createQuery() },
    ])(
      "does not track a new name of a $clause when the question changes before the name applies",
      async ({ name, query }) => {
        const { getEvents, changeHostQuery, onUpdateQuestion } = setup({
          query,
        });
        const { waitForUpdates, release } = holdNameUpdates();

        await rename(name, "Renamed");
        await waitForUpdates(1);
        changeHostQuery((query) => Lib.limit(query, 0, 10));
        await release();

        expect(onUpdateQuestion).not.toHaveBeenCalled();
        expect(getEvents("custom_expression_renamed")).toEqual([]);
      },
    );

    it("tracks only the name that applies when a second rename replaces the first one", async () => {
      const { getEvents, onUpdateQuestion } = setup({
        query: createOrdersQuery({ hasColumns: true }),
      });
      const { waitForUpdates, release } = holdNameUpdates();

      await rename("Double tax", "First");
      await rename("Dependent", "Second");
      await waitForUpdates(2);
      await release();

      expect(
        await screen.findByRole("group", { name: "Second" }),
      ).toBeInTheDocument();
      expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
      expect(getEvents("custom_expression_renamed")).toEqual([
        customColumnEvent("custom_expression_renamed", {
          event_detail: "existing",
        }),
      ]);
    });
  });

  describe("Ask AI", () => {
    it("tracks the modes that the user picks, and not the automatic ones", async () => {
      const { answerAi, getEvents } = setup({ hasAi: true });
      const modeEvent = (event_detail: string) =>
        customColumnEvent("custom_expression_mode_switched", { event_detail });

      await openNewColumn();
      await askAi("double the tax");
      await answerAi({ status: "generated", expression: "[Tax] * 2" });
      await screen.findByRole("button", { name: "Done" });
      expect(getEvents("custom_expression_mode_switched")).toEqual([]);

      await clickMode("Ask AI");
      await clickMode("Write an expression");
      await replaceFormula("");
      await pressKey("Backspace");
      const prompt = await screen.findByRole("textbox", {
        name: "Prompt for AI",
      });
      await userEvent.clear(prompt);
      await userEvent.type(prompt, "=");

      expect(getEvents("custom_expression_mode_switched")).toEqual([
        modeEvent("ai"),
        modeEvent("code"),
        modeEvent("ai"),
        modeEvent("code"),
      ]);
    });

    it.each([
      { origin: "ai_generated", nextFormula: null },
      { origin: "ai_edited", nextFormula: "[Tax] * 3" },
    ])("tracks an applied formula as $origin", async (testCase) => {
      const { origin, nextFormula } = testCase;
      const { answerAi, getEvents } = setup({ hasAi: true });

      await openNewColumn();
      await askAi("double the tax");
      await answerAi({ status: "generated", expression: "[Tax]*2" });
      await screen.findByRole("button", { name: "Done" });
      if (nextFormula !== null) {
        await replaceFormula(nextFormula);
        await run();
      }
      await clickDone();

      expect(getEvents("custom_expression_applied")).toEqual([
        customColumnEvent("custom_expression_applied", {
          event_detail: origin,
        }),
      ]);
    });

    it("tracks a formula written after the AI formula is erased as manual", async () => {
      const { answerAi, getEvents } = setup({ hasAi: true });

      await openNewColumn();
      await askAi("double the tax");
      await answerAi({ status: "generated", expression: "[Tax] * 2" });
      await screen.findByRole("button", { name: "Done" });
      await replaceFormula("");
      await pasteText("[Total] + 1");
      await run();
      await clickDone();

      expect(getEvents("custom_expression_applied")).toEqual([
        customColumnEvent("custom_expression_applied", {
          event_detail: "manual",
        }),
      ]);
    });

    it.each([
      {
        action: "undoes the AI formula",
        origin: "manual",
        formula: "[Tax] * 3",
        change: () => pressKey("z", { modKey: true }),
      },
      {
        action: "undoes and redoes the AI formula",
        origin: "ai_generated",
        formula: "[Tax] * 4",
        change: async () => {
          await pressKey("z", { modKey: true });
          await pressKey("y", { modKey: true });
        },
      },
      {
        action: "undoes the AI formula and edits their own",
        origin: "manual",
        formula: "[Tax] * 35",
        change: async () => {
          await pressKey("z", { modKey: true });
          await setCursorPosition("[Tax] * 3".length);
          await typeText("5");
        },
      },
    ])(
      "tracks $origin when the user $action",
      async ({ origin, formula, change }) => {
        const { answerAi, getEvents } = setup({
          query: createOrdersQuery({ hasColumns: true }),
          hasAi: true,
        });

        await openColumn("Double tax", "[Tax] * 2");
        await replaceFormula("[Tax] * 3");
        // a cursor move ends the undo step of the manual draft
        await setCursorPosition(0);
        await clickMode("Ask AI");
        await askAi("four times the tax");
        await answerAi({ status: "generated", expression: "[Tax] * 4" });
        await waitFor(() => expect(getEditorValue()).toBe("[Tax] * 4"));
        await change();
        expect(getEditorValue()).toBe(formula);
        await finish();

        expect(getEvents("custom_expression_applied")).toEqual([
          customColumnEvent("custom_expression_applied", {
            event_detail: origin,
          }),
        ]);
      },
    );

    it.each([
      {
        action: "pastes another formula over all the text",
        origin: "manual",
        change: async () => {
          await selectAll();
          await pasteText("[Total] + 1");
        },
      },
      {
        action: "types a formula that starts with a bracket over all the text",
        origin: "manual",
        change: async () => {
          await selectAll();
          await typeText("[Total] + 1");
          expect(getEditorValue()).toBe("[Total] + 1");
        },
      },
      {
        action: "inserts a snippet over all the text",
        origin: "manual",
        change: async () => {
          await selectAll();
          await insertProductSnippet();
          expect(getEditorValue()).toBe("[Total] * [Discount]");
        },
      },
      {
        action: "adds a snippet after the AI formula",
        origin: "ai_edited",
        change: async () => {
          await setCursorPosition("[Tax]".length);
          await typeText(" + ");
          await insertProductSnippet();
          expect(getEditorValue()).toBe("[Tax] + [Total] * [Discount]");
        },
      },
      {
        action: "pastes the same formula with other spaces over all the text",
        origin: "ai_generated",
        change: async () => {
          await selectAll();
          await pasteText("  [Tax]");
        },
      },
      {
        action: "undoes a paste over all the text and edits the AI formula",
        origin: "ai_edited",
        change: async () => {
          await selectAll();
          await pasteText("[Total] + 1");
          await pressKey("z", { modKey: true });
          expect(getEditorValue()).toBe("[Tax]");
          await setCursorPosition("[Tax]".length);
          await typeText(" + 1");
        },
      },
      {
        action: "wraps all the text in parentheses and adds to it",
        origin: "ai_edited",
        change: async () => {
          await selectAll();
          await typeText("(");
          expect(getEditorValue()).toBe("([Tax])");
          await setCursorPosition("([Tax])".length);
          await typeText(" * 2");
        },
      },
      {
        action: "changes the only column with a completion",
        origin: "ai_edited",
        change: async () => {
          await selectRange(1, 4);
          await typeText("Tot");
          await waitForCompletions();
          await pressKey("Enter");
          expect(getEditorValue()).toBe("[Total]");
        },
      },
    ])("tracks $origin when the user $action", async ({ origin, change }) => {
      const { answerAi, getEvents } = setup({ hasAi: true });

      await openNewColumn();
      await askAi("the tax");
      await answerAi({ status: "generated", expression: "[Tax]" });
      await screen.findByRole("button", { name: "Done" });
      await waitFor(() => expect(getEditorValue()).toBe("[Tax]"));
      await change();
      await finish();

      expect(getEvents("custom_expression_applied")).toEqual([
        customColumnEvent("custom_expression_applied", {
          event_detail: origin,
        }),
      ]);
    });

    it("tracks the result of each prompt", async () => {
      const { answerAi, getEvents } = setup({ hasAi: true });
      const event = "custom_expression_ai_generation_completed";

      await openNewColumn();
      await askAi("double the tax");
      expect(getEvents(event)).toEqual([]);
      await answerAi({ status: "error", message: "No answer" });
      expect(getEvents(event)).toEqual([aiEvent("generate", "failure")]);

      await clickButton("Run");
      await answerAi({ status: "generated", expression: "Sum([Tax])" });
      await waitFor(() =>
        expect(getEvents(event).at(-1)).toEqual(aiEvent("generate", "invalid")),
      );

      await clickButton("Run");
      await answerAi({ status: "generated", expression: "[Tax] * 2" });
      await screen.findByRole("button", { name: "Done" });
      expect(getEvents(event).at(-1)).toEqual(aiEvent("generate", "success"));

      await clickMode("Ask AI");
      await askAi(" and round it");
      await clickButton("Stop");
      await waitFor(() =>
        expect(getEvents(event).at(-1)).toEqual(aiEvent("revise", "cancelled")),
      );
      expect(getEvents(event)).toHaveLength(4);
    });

    it("tracks a prompt as cancelled when the user discards the editor", async () => {
      const { getEvents } = setup({ hasAi: true });

      await openNewColumn();
      await askAi("double the tax");
      await clickButton("Remove Untitled");
      await clickButton("Discard changes");

      await waitFor(() =>
        expect(getEvents("custom_expression_ai_generation_completed")).toEqual([
          aiEvent("generate", "cancelled"),
        ]),
      );
    });
  });

  describe("sidebar", () => {
    const PANEL = { name: "List of expressions" };

    it("tracks how the list opens and the snippets that the user inserts from it", async () => {
      const { getEvents } = setup();
      const names = [
        "custom_expression_sidebar_opened",
        "custom_expression_snippet_inserted",
      ];
      const openedEvent = (event_detail: string) =>
        customColumnEvent("custom_expression_sidebar_opened", { event_detail });

      await openNewColumnCode();
      await clickButton("Open list of expressions");
      const panel = screen.getByRole("complementary", PANEL);
      await userEvent.click(
        within(panel).getByRole("radio", { name: "Snippets" }),
      );
      await userEvent.click(
        within(panel).getByRole("button", { name: /^Count characters/ }),
      );
      const buttonEvents = [
        openedEvent("button"),
        customColumnEvent("custom_expression_snippet_inserted"),
      ];
      expect(getEvents(...names)).toEqual(buttonEvents);

      await userEvent.click(
        within(panel).getByRole("button", {
          name: "Close list of expressions",
        }),
      );
      await replaceFormula("");
      await typeText("concat(");
      await waitForCompletions();
      await clickCompletion("Open list of expressions");
      await screen.findByRole("complementary", PANEL);
      expect(getEvents(...names)).toEqual([
        ...buttonEvents,
        openedEvent("autocomplete"),
      ]);
    });

    it("does not track the switch to code that a snippet makes", async () => {
      const { getEvents } = setup({ hasAi: true });

      await openNewColumn();
      await clickMode("Write an expression");
      await clickButton("Open list of expressions");
      await clickMode("Ask AI");
      const panel = screen.getByRole("complementary", PANEL);
      await userEvent.click(
        within(panel).getByRole("radio", { name: "Snippets" }),
      );
      await userEvent.click(
        within(panel).getByRole("button", { name: /^Count characters/ }),
      );

      expect(
        screen.getByRole("radio", { name: "Write an expression" }),
      ).toBeChecked();
      expect(getEvents("custom_expression_mode_switched")).toEqual([
        customColumnEvent("custom_expression_mode_switched", {
          event_detail: "code",
        }),
        customColumnEvent("custom_expression_mode_switched", {
          event_detail: "ai",
        }),
      ]);
    });
  });

  describe("SQL conversion", () => {
    const OFFERED = "custom_expression_sql_conversion_offered";
    const COMPLETED = "custom_expression_sql_conversion_completed";

    async function runSql(sql: string) {
      await pasteText(sql);
      await clickButton("Run");
      await screen.findByRole("alert");
    }

    it("tracks a direct conversion separately from Done", async () => {
      const { getEvents } = setup();

      await openNewColumnCode();
      await runSql("discount IS NULL");
      await clickButton("Convert to a custom expression");
      await waitFor(() => expect(getEditorValue()).toBe("isNull([Discount])"));

      expect(
        getEvents(OFFERED, COMPLETED, "custom_expression_applied"),
      ).toEqual([
        customColumnEvent(OFFERED),
        customColumnEvent(COMPLETED, { result: "converted" }),
      ]);
    });

    it("tracks one offer and each decision of the review", async () => {
      const { getEvents } = setup();

      await openNewColumnCode();
      await runSql(DISCOUNT_CASE);
      await clickButton("Convert to a custom expression");
      expect(getEvents(OFFERED, COMPLETED)).toEqual([
        customColumnEvent(OFFERED),
      ]);

      await clickButton(/Reject/);
      await clickButton("Convert to a custom expression");
      await clickButton(/Accept/);

      expect(getEvents(OFFERED, COMPLETED)).toEqual([
        customColumnEvent(OFFERED),
        customColumnEvent(COMPLETED, { result: "rejected" }),
        customColumnEvent(COMPLETED, { result: "accepted" }),
      ]);
    });

    it("does not track a hint without a conversion", async () => {
      const { getEvents } = setup();

      await openNewColumnCode();
      await runSql("CASE WHEN price IS NULL THEN 1 ELSE 0 END");

      expect(getEvents(OFFERED)).toEqual([]);
    });
  });
});
