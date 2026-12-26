jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";

import { createMockMetadata } from "__support__/metadata";
import {
  setupDatabaseAutocompleteSuggestionsEndpoint,
  setupDatabaseCardAutocompleteSuggestionsEndpoint,
  setupDatabaseCardColumnAutocompleteSuggestionsEndpoint,
  setupNativeQuerySnippetEndpoints,
} from "__support__/server-mocks";
import {
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import * as Browser from "metabase/utils/browser";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type { NativeQuerySnippet } from "metabase-types/api";
import {
  createMockCardAutocompleteSuggestion,
  createMockCardColumnAutocompleteSuggestion,
  createMockDatabase,
  createMockFieldAutocompleteSuggestion,
  createMockTableAutocompleteSuggestion,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import {
  CodeMirrorEditor,
  type CodeMirrorEditorProps,
} from "./CodeMirrorEditor";
import { getDiffControls } from "./test-utils";

const ORIGINAL =
  "SELECT *\nFROM orders\nWHERE id = 1\nGROUP BY id\nORDER BY id\nLIMIT 10";
const PROPOSED = ORIGINAL.replace("WHERE id = 1", "WHERE id = 2");
const MONGO_DB_ID = 2;

type SetupOpts = {
  text?: string;
  readOnly?: boolean;
  snippets?: NativeQuerySnippet[];
  proposedText?: string;
  engine?: string;
};

function setup({
  text = "",
  readOnly = false,
  snippets = [],
  proposedText,
  engine,
}: SetupOpts = {}) {
  const onChange = jest.fn();
  const onCursorMoveOverCardTag = jest.fn();
  const onRightClickSelection = jest.fn();
  const onSelectionChange = jest.fn();
  const onAcceptProposed = jest.fn();
  const onRejectProposed = jest.fn();
  const onRunQuery = jest.fn();
  const onFormatQuery = jest.fn();

  setupNativeQuerySnippetEndpoints({ snippets });

  const database = createSampleDatabase(engine ? { engine } : undefined);
  const metadata = createMockMetadata({
    databases: [database],
  });
  const provider = createMetadataProvider({
    databaseId: database.id,
    metadata,
  });

  const query = Lib.createTestNativeQuery(provider, { query: text });

  const props: CodeMirrorEditorProps = {
    query,
    proposedQuery:
      proposedText !== undefined
        ? Lib.createTestNativeQuery(provider, { query: proposedText })
        : undefined,
    onAcceptProposed,
    onRejectProposed,
    onRunQuery,
    onFormatQuery,
    onChange,
    readOnly,
    onCursorMoveOverCardTag,
    onRightClickSelection,
    onSelectionChange,
  };
  const { rerender, container } = renderWithProviders(
    <CodeMirrorEditor {...props} />,
  );

  return {
    container,
    onChange,
    onCursorMoveOverCardTag,
    onRightClickSelection,
    onSelectionChange,
    onAcceptProposed,
    onRejectProposed,
    onRunQuery,
    onFormatQuery,
    createQuery: (text: string) =>
      Lib.createTestNativeQuery(provider, { query: text }),
    rerender: (overrides: Partial<CodeMirrorEditorProps>) =>
      rerender(<CodeMirrorEditor {...props} {...overrides} />),
  };
}

async function findCompletions() {
  const listbox = await screen.findByRole("listbox", { name: "Completions" });
  return within(listbox)
    .getAllByRole("option")
    .map((option) => option.textContent ?? "");
}

describe("CodemirrorEditor", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it.each([
    ["an earlier line", "FROM orders", "FROM people"],
    ["the same line", "WHERE id = 1", "WHERE id = 3"],
    ["a later line", "ORDER BY id", "ORDER BY total"],
  ])(
    "keeps the buttons under a second proposal on %s",
    async (_name, before, after) => {
      const { createQuery, rerender } = setup({ text: ORIGINAL });
      rerender({ proposedQuery: createQuery(PROPOSED) });
      expect(getDiffControls().previousLine).toHaveTextContent("WHERE id = 2");

      rerender({ proposedQuery: createQuery(ORIGINAL.replace(before, after)) });

      await waitFor(() =>
        expect(screen.getByRole("textbox")).toHaveTextContent(after),
      );
      expect(getDiffControls().previousLine).toHaveTextContent(after);
    },
  );

  it("keeps the buttons after undoing a proposal", async () => {
    const { createQuery, rerender } = setup({ text: ORIGINAL });
    rerender({ proposedQuery: createQuery(PROPOSED) });
    expect(getDiffControls().previousLine).toHaveTextContent("WHERE id = 2");

    fireEvent.keyDown(screen.getByRole("textbox"), {
      key: "z",
      code: "KeyZ",
      ctrlKey: true,
    });

    await waitFor(() =>
      expect(screen.getByRole("textbox")).toHaveTextContent("WHERE id = 1"),
    );
    expect(getDiffControls().previousLine).toHaveTextContent("LIMIT 10");
  });

  it("keeps the editor configuration and styles stable when callbacks change", async () => {
    const { rerender, onRejectProposed } = setup({
      text: ORIGINAL,
      proposedText: PROPOSED,
    });

    await waitForRequestsToSettle();

    const styleRuleCount = () =>
      Array.from(document.styleSheets).reduce(
        (count, sheet) => count + sheet.cssRules.length,
        0,
      );
    const before = styleRuleCount();
    const reject = jest.fn();

    rerender({ onRejectProposed: reject });

    expect(styleRuleCount()).toBe(before);
    expect(getDiffControls().previousLine).toHaveTextContent("WHERE id = 2");
    fireEvent.keyDown(screen.getByRole("textbox"), {
      key: "x",
      altKey: true,
      ctrlKey: true,
    });
    expect(reject).toHaveBeenCalledTimes(1);
    expect(onRejectProposed).not.toHaveBeenCalled();
  });

  it("renders working review buttons when the changed chunk is outside the viewport", async () => {
    const { container, onAcceptProposed } = setup({
      text: "SELECT 1",
      proposedText: Array.from(
        { length: 3000 },
        (_, line) => `SELECT ${line}`,
      ).join("\n"),
    });
    await screen.findByRole("button", { name: /Accept/ });
    const { row, parent } = getDiffControls(container);
    expect(parent).toHaveClass("cm-editor");
    expect(screen.getByRole("textbox")).not.toHaveTextContent("SELECT 2999");
    await userEvent.click(within(row).getByRole("button", { name: /Accept/ }));
    expect(onAcceptProposed).toHaveBeenCalledTimes(1);
  });

  it("Should render the natie query's text", async () => {
    const text = "SELECT 1;";

    setup({ text });

    await waitForRequestsToSettle();

    expect(screen.getByRole("textbox")).toHaveTextContent(text);
  });

  it.each([
    ["Accept", "onAcceptProposed"],
    ["Reject", "onRejectProposed"],
  ] as const)("resolves the proposal with %s", async (label, callback) => {
    const callbacks = setup({ text: "SELECT 1", proposedText: "SELECT 2" });

    await userEvent.click(
      screen.getByRole("button", { name: new RegExp(label) }),
    );

    expect(callbacks[callback]).toHaveBeenCalledTimes(1);
  });

  it.each([
    {
      platform: "Linux",
      isWindows: false,
      hint: "CtrlAlt",
      modifiers: { ctrlKey: true, altKey: true },
    },
    {
      platform: "Windows",
      isWindows: true,
      hint: "AltShift",
      modifiers: { altKey: true, shiftKey: true },
    },
  ])(
    "resolves the proposal with the $platform shortcuts",
    async ({ isWindows, hint, modifiers }) => {
      jest.spyOn(Browser, "isWindows").mockReturnValue(isWindows);
      const { onAcceptProposed, onRejectProposed, onRunQuery } = setup({
        text: "SELECT 1",
        proposedText: "SELECT 2",
      });

      await waitForRequestsToSettle();

      expect(screen.getByRole("button", { name: /Accept/ })).toHaveTextContent(
        `Accept${hint}Y`,
      );
      expect(screen.getByRole("button", { name: /Reject/ })).toHaveTextContent(
        `Reject${hint}X`,
      );

      fireEvent.keyDown(screen.getByRole("textbox"), {
        key: "y",
        code: "KeyY",
        ...modifiers,
      });
      expect(onAcceptProposed).toHaveBeenCalledTimes(1);

      fireEvent.keyDown(screen.getByRole("textbox"), {
        key: "x",
        code: "KeyX",
        ...modifiers,
      });
      expect(onRejectProposed).toHaveBeenCalledTimes(1);
      expect(onRunQuery).not.toHaveBeenCalled();
    },
  );

  it("runs the query with Ctrl+Enter while reviewing a proposal", async () => {
    const { onRunQuery } = setup({
      text: "SELECT 1",
      proposedText: "SELECT 2",
    });

    await waitForRequestsToSettle();

    fireEvent.keyDown(screen.getByRole("textbox"), {
      key: "Enter",
      ctrlKey: true,
    });

    expect(onRunQuery).toHaveBeenCalledTimes(1);
  });

  it("reports the card id when the cursor moves into a card tag", async () => {
    const { onCursorMoveOverCardTag } = setup({
      text: "SELECT {{#42-foo}} FROM t",
    });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("{ArrowRight>3/}");
    expect(onCursorMoveOverCardTag).not.toHaveBeenCalled();

    await userEvent.keyboard("{ArrowRight>8/}");
    expect(onCursorMoveOverCardTag).toHaveBeenLastCalledWith(42);

    await userEvent.keyboard("{ArrowRight>9/}");
    const callsUntilAfterTag = onCursorMoveOverCardTag.mock.calls.length;
    await userEvent.keyboard("{ArrowRight>3/}");
    expect(onCursorMoveOverCardTag).toHaveBeenCalledTimes(callsUntilAfterTag);
  });

  it("completes columns of the cards referenced in the query", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [],
    });
    setupDatabaseCardColumnAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockCardColumnAutocompleteSuggestion({
          name: "A_UNIQUE_COLUMN_NAME",
          card_name: "Referenced Question",
          database_type: "int4",
        }),
      ],
    });
    setup({ text: "SELECT * FROM {{#42-referenced-question}}" });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("{Control>}{End}{/Control} a_uni");

    expect(
      await screen.findByRole("listbox", { name: "Completions" }),
    ).toHaveTextContent("A_UNIQUE_COLUMN_NAME");
  });

  it("inserts the quoted name and keeps the rest of the line", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [],
    });
    setupDatabaseCardColumnAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockCardColumnAutocompleteSuggestion({
          name: "Cat__UNIQUE",
          quoted_name: '"Cat__UNIQUE"',
          card_name: "Referenced Question",
          database_type: "int4",
        }),
      ],
    });
    const { onChange } = setup({ text: "SELECT  FROM {{#42-question}}" });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("{Control>}{Home}{/Control}{ArrowRight>7/}cat__u");
    await userEvent.click(await screen.findByRole("option", { name: /NIQUE/ }));

    expect(onChange).toHaveBeenLastCalledWith(
      'SELECT "Cat__UNIQUE" FROM {{#42-question}}',
      expect.anything(),
    );
  });

  it("completes card names inside a card tag", async () => {
    const suggestion = createMockCardAutocompleteSuggestion({
      id: 51,
      name: "A People Question",
      type: "question",
      collection_name: null,
    });
    setupDatabaseCardAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [suggestion],
    });
    setup({ text: "SELECT * FROM " });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("{Control>}{End}{/Control}{{{{#peo");

    expect(
      await screen.findByRole("listbox", { name: "Completions" }),
    ).toHaveTextContent("#51-a-people-question");
  });

  it("lists tables, columns and keywords together in the completions", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockFieldAutocompleteSuggestion({
          name: "SEATS",
          table_name: "ACCOUNTS",
          database_type: "INTEGER",
        }),
      ],
    });
    setup({ engine: "h2" });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("se");

    await waitFor(async () => {
      const completions = await findCompletions();
      expect(completions).toContain("SEATSACCOUNTS INTEGER");
    });
    expect(await findCompletions()).toContain("SELECTkeyword");
  });

  it("lists a column once when several tables have it", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockFieldAutocompleteSuggestion({
          name: "ACCOUNT_ID",
          table_name: "FEEDBACK",
          database_type: "INTEGER",
        }),
        createMockFieldAutocompleteSuggestion({
          name: "ACCOUNT_ID",
          table_name: "INVOICES",
          database_type: "INTEGER",
        }),
        createMockFieldAutocompleteSuggestion({
          name: "ACCOUNT_ID",
          table_name: "ANALYTIC_EVENTS",
          database_type: "INTEGER",
        }),
      ],
    });
    setup();

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("acc");

    await waitFor(async () => {
      const completions = await findCompletions();
      expect(completions).toContain("ACCOUNT_IDFEEDBACK INTEGER");
    });
    const accountIds = (await findCompletions()).filter((completion) =>
      completion.startsWith("ACCOUNT_ID"),
    );
    expect(accountIds).toHaveLength(1);
  });

  it("lists local aliases of the query in the completions", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockFieldAutocompleteSuggestion({
          name: "order_mode",
          table_name: "ORDERS",
          database_type: "VARCHAR",
        }),
      ],
    });
    setup({
      engine: "h2",
      text: "SELECT date_trunc('month', CREATED_AT) as order_month FROM ORDERS GROUP BY ",
    });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("{Control>}{End}{/Control}order_mo");

    expect(await findCompletions()).toContain("order_monthlocal");
  });

  it("lists mongo keywords, tables and fields in the completions", async () => {
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId: 1,
      suggestions: [
        createMockTableAutocompleteSuggestion({
          name: "products",
          quoted_name: null,
        }),
        createMockFieldAutocompleteSuggestion({
          name: "group_id",
          table_name: "orders",
          database_type: "INTEGER",
        }),
        createMockFieldAutocompleteSuggestion({
          name: "price",
          table_name: "products",
          database_type: "DOUBLE",
        }),
        createMockFieldAutocompleteSuggestion({
          name: "product_id",
          table_name: "orders",
          database_type: "INTEGER",
        }),
      ],
    });
    setup({ engine: "mongo" });

    await waitForRequestsToSettle();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard('[[{{ "$grou');

    const groupCompletions = (await findCompletions()).filter((completion) =>
      completion.startsWith("$group"),
    );
    expect(groupCompletions).toEqual(["$groupkeyword"]);

    await userEvent.keyboard('p": {{ "pr');

    await waitFor(async () => {
      const completions = await findCompletions();
      expect(completions).toEqual(
        expect.arrayContaining([
          "priceproducts DOUBLE",
          "product_idorders INTEGER",
          "productsTable",
        ]),
      );
    });
  });

  it("keeps read-only proposals read-only", async () => {
    setup({ text: "SELECT 1", proposedText: "SELECT 2", readOnly: true });

    await waitForRequestsToSettle();

    expect(
      screen.queryByRole("button", { name: /Accept/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Reject/ }),
    ).not.toBeInTheDocument();
  });

  describe("keyboard shortcuts", () => {
    beforeEach(() => {
      setupDatabaseAutocompleteSuggestionsEndpoint({
        databaseId: 1,
        suggestions: [],
      });
      setupDatabaseCardAutocompleteSuggestionsEndpoint({
        databaseId: 1,
        suggestions: [],
      });
    });

    async function typeAtEnd(keys: string) {
      await waitForRequestsToSettle();
      await userEvent.click(screen.getByRole("textbox"));
      await userEvent.keyboard(`{Control>}{End}{/Control}${keys}`);
    }

    it("runs the query with Ctrl+Enter without inserting a newline", async () => {
      const { onRunQuery, onChange } = setup({ text: "SELECT 1" });

      await typeAtEnd("{Control>}{Enter}{/Control}");

      expect(onRunQuery).toHaveBeenCalledTimes(1);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("formats the query with Shift+Ctrl+F", async () => {
      const { onFormatQuery } = setup({ text: "SELECT 1" });

      await typeAtEnd("{Shift>}{Control>}f{/Control}{/Shift}");

      expect(onFormatQuery).toHaveBeenCalledTimes(1);
    });

    it("inserts a tab at the cursor and indents the selected lines", async () => {
      const { onChange } = setup({ text: "SELECT" });

      await typeAtEnd("{Tab}");
      expect(onChange).toHaveBeenLastCalledWith("SELECT\t", expect.anything());

      await userEvent.keyboard("{Control>}a{/Control}{Tab}");
      expect(onChange).toHaveBeenLastCalledWith(
        "\tSELECT\t",
        expect.anything(),
      );
    });

    it("keeps the indentation of the previous line on a new line", async () => {
      const { onChange } = setup();

      await typeAtEnd("{Tab}SELECT{Enter}FOO");

      expect(onChange).toHaveBeenLastCalledWith(
        "\tSELECT\n\tFOO",
        expect.anything(),
      );
    });

    it("indents json-like queries with two spaces", async () => {
      const { onChange } = setup({ engine: "mongo" });

      await typeAtEnd("{Tab}");
      expect(onChange).toHaveBeenLastCalledWith("  ", expect.anything());

      await userEvent.keyboard(
        '{Control>}a{/Control}{Backspace}[[{Enter}{{{Enter}"foo": "bar",{Enter}"baz"',
      );
      expect(onChange).toHaveBeenLastCalledWith(
        ["[", "  {", '    "foo": "bar",', '    "baz"', "  }", "]"].join("\n"),
        expect.anything(),
      );
    });

    it("indents with two spaces after the query engine changes to a json-like one", async () => {
      const mongoDatabase = createMockDatabase({
        id: MONGO_DB_ID,
        engine: "mongo",
      });
      setupDatabaseAutocompleteSuggestionsEndpoint({
        databaseId: MONGO_DB_ID,
        suggestions: [],
      });
      setupDatabaseCardAutocompleteSuggestionsEndpoint({
        databaseId: MONGO_DB_ID,
        suggestions: [],
      });
      const mongoProvider = createMetadataProvider({
        databaseId: MONGO_DB_ID,
        metadata: createMockMetadata({ databases: [mongoDatabase] }),
      });
      const { onChange, rerender } = setup();

      rerender({
        query: Lib.createTestNativeQuery(mongoProvider, { query: "" }),
      });
      await typeAtEnd("{Tab}");

      expect(onChange).toHaveBeenLastCalledWith("  ", expect.anything());
    });
  });
});
