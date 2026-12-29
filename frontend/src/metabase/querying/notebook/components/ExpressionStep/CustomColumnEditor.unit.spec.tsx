jest.unmock("@uiw/react-codemirror");

import { completionStatus } from "@codemirror/autocomplete";
import userEvent from "@testing-library/user-event";
import { type ReactNode, useState } from "react";
import { useMount } from "react-use";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  type AiFormulaRequest,
  type AiFormulaResult,
  type AiFormulaGenerator,
  type AiFormulaGeneratorAccess,
  AiFormulaGeneratorProvider,
} from "metabase/querying/components/expressions/AiFormulaGenerator";
import {
  focusEditor,
  getEditorValue,
  getEditorView,
  pasteText,
  setCursorPosition,
  typeText,
  waitForCompletions,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  NotebookEditorProvider,
  type NotebookEditorTarget,
  useNotebookEditor,
} from "../NotebookEditorProvider";

import { CustomColumnEditor } from "./CustomColumnEditor";

const STEP_ID = "expression-step";

type GeneratorCall = {
  request: AiFormulaRequest;
  signal: AbortSignal;
  respond: (result: AiFormulaResult) => void;
};

function createGenerator(access: AiFormulaGeneratorAccess = "available") {
  const calls: GeneratorCall[] = [];
  const generator: AiFormulaGenerator = {
    access,
    generate: (request, signal) => {
      const response = defer<AiFormulaResult>();
      calls.push({ request, signal, respond: response.resolve });
      return response.promise;
    },
  };
  return { generator, calls };
}

function createOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
}

function createOrdersQueryWithExpression(name = "Subtotal + Tax") {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name,
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "SUBTOTAL" },
                { type: "column", name: "TAX" },
              ],
            },
          },
        ],
      },
    ],
  });
}

type HarnessProps = {
  query: Lib.Query;
  target: NotebookEditorTarget;
  customName?: string;
  updateQuery: (query: Lib.Query) => Promise<boolean>;
  showPreview: (query: Lib.Query) => void;
};

function Harness({
  query,
  target,
  customName,
  updateQuery,
  showPreview,
}: HarnessProps) {
  const { activeEditor, openEditor, closeEditor } = useNotebookEditor();
  // the notebook keeps the same draft preview across renders
  const [draftPreview] = useState(() => ({
    show: showPreview,
    discard: jest.fn<void, []>(),
    commit: jest.fn<void, []>(),
    close: jest.fn<void, []>(),
    setDraftRefresh: jest.fn<void, [(() => void) | null]>(),
  }));

  useMount(() => openEditor(STEP_ID, target));

  if (activeEditor === null) {
    return null;
  }
  return (
    <>
      <button onClick={closeEditor}>Close the editor</button>
      <CustomColumnEditor
        key={activeEditor.session}
        query={query}
        stageIndex={0}
        target={activeEditor.target}
        customName={customName}
        reportTimezone="UTC"
        draftPreview={draftPreview}
        updateQuery={updateQuery}
        onDraftNameChange={jest.fn<void, [string | undefined]>()}
      />
    </>
  );
}

/** Gives the editor a side panel, as the notebook does. */
function NotebookWithSidePanel({ children }: { children: ReactNode }) {
  const [sidePanel, setSidePanel] = useState<HTMLDivElement | null>(null);
  return (
    <NotebookEditorProvider sidePanelContainer={sidePanel}>
      {children}
      <div ref={setSidePanel} data-testid="side-panel" />
    </NotebookEditorProvider>
  );
}

type SetupOpts = {
  query?: Lib.Query;
  isEditing?: boolean;
  customName?: string;
  generator?: AiFormulaGenerator;
};

async function setup({
  query = createOrdersQuery(),
  isEditing = false,
  customName,
  generator,
}: SetupOpts = {}) {
  setupDatabaseEndpoints(createSampleDatabase());
  mockGetBoundingClientRect();
  const updateQuery = jest.fn<Promise<boolean>, [Lib.Query]>(async () => true);
  const showPreview = jest.fn<void, [Lib.Query]>();
  const target: NotebookEditorTarget = isEditing
    ? { type: "edit", clause: Lib.expressions(query, 0)[0] }
    : { type: "new" };

  const renderTree = (query: Lib.Query) => {
    const harness = (
      <NotebookWithSidePanel>
        <Harness
          query={query}
          target={target}
          customName={customName}
          updateQuery={updateQuery}
          showPreview={showPreview}
        />
      </NotebookWithSidePanel>
    );
    return generator !== undefined ? (
      <AiFormulaGeneratorProvider generator={generator}>
        {harness}
      </AiFormulaGeneratorProvider>
    ) : (
      harness
    );
  };
  const { rerender } = renderWithProviders(renderTree(query));
  await screen.findByTestId("expression-editor");

  /** Changes the notebook query, as a change to another step or column does. */
  function changeQuery(nextQuery: Lib.Query) {
    rerender(renderTree(nextQuery));
  }

  function getAddedExpressionNames() {
    expect(updateQuery).toHaveBeenCalled();
    const lastQuery = updateQuery.mock.lastCall?.[0];
    if (lastQuery === undefined) {
      return [];
    }
    return Lib.expressions(lastQuery, 0).map(
      (expression) => Lib.displayInfo(lastQuery, 0, expression).displayName,
    );
  }

  return { updateQuery, showPreview, getAddedExpressionNames, changeQuery };
}

function getPromptInput() {
  return screen.getByRole("textbox", { name: "Prompt for AI" });
}

async function sendPrompt(prompt: string) {
  await userEvent.type(getPromptInput(), prompt);
  await userEvent.type(getPromptInput(), "{Control>}{Enter}{/Control}");
}

function getCode() {
  return getEditorValue();
}

describe("CustomColumnEditor > Ask AI", () => {
  it("starts a new column in Ask AI mode, and puts a valid generated formula in the code and the preview", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview, getAddedExpressionNames } = await setup({
      generator,
    });

    expect(
      screen.getByRole("radio", { name: "Ask AI", checked: true }),
    ).toBeInTheDocument();
    expect(getPromptInput()).toHaveAccessibleDescription(
      "Ask AI, or type = to write an expression",
    );
    await sendPrompt("add tax to the subtotal");

    expect(calls).toHaveLength(1);
    expect(calls[0].request).toMatchObject({
      mode: "expression",
      prompt: "add tax to the subtotal",
      table_name: "Orders",
    });
    expect(calls[0].request.source).toBeUndefined();
    expect(calls[0].request.columns).toContainEqual({
      name: "[Subtotal]",
      type: "number",
    });

    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );

    await waitFor(() => expect(showPreview).toHaveBeenCalled());
    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
    expect(getCode()).toBe("[Subtotal] + [Tax]");
    await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());

    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(getAddedExpressionNames()).toEqual(["Subtotal + Tax"]);
  });

  it("keeps the focus where the user moved it while AI answers", async () => {
    const { generator, calls } = createGenerator();
    await setup({ generator });
    await sendPrompt("add tax to the subtotal");
    const outsideButton = screen.getByRole("button", {
      name: "Close the editor",
    });
    act(() => outsideButton.focus());

    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );

    await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));
    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
    expect(outsideButton).toHaveFocus();
  });

  it("opens an existing column in code mode, and sends its formula with the prompt", async () => {
    const { generator, calls } = createGenerator();
    await setup({
      query: createOrdersQueryWithExpression(),
      isEditing: true,
      generator,
    });

    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
    await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    expect(screen.getByTestId("ai-prompt-attachment")).toHaveTextContent(
      "= [Subtotal] + [Tax]",
    );
    await sendPrompt("round it");

    expect(calls[0].request.source).toBe("[Subtotal] + [Tax]");
  });

  it("keeps a name given to a new column before the formula is generated", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview, getAddedExpressionNames } = await setup({
      customName: "Order total",
      generator,
    });

    await sendPrompt("add tax to the subtotal");
    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );
    await waitFor(() => expect(showPreview).toHaveBeenCalled());
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(getAddedExpressionNames()).toEqual(["Order total"]);
  });

  it.each([
    ["a custom name", "Order total", "Order total"],
    ["a name from its formula", "Subtotal + Tax", "round(Subtotal + Tax)"],
  ])(
    "names an existing column with %s as before when AI changes its formula",
    async (_, name, expectedName) => {
      const { generator, calls } = createGenerator();
      const { showPreview, getAddedExpressionNames } = await setup({
        query: createOrdersQueryWithExpression(name),
        isEditing: true,
        generator,
      });
      await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));

      await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
      await sendPrompt("round it");
      await act(async () =>
        calls[0].respond({
          status: "generated",
          expression: "round([Subtotal] + [Tax])",
          name: "Rounded total",
        }),
      );
      await waitFor(() => expect(showPreview).toHaveBeenCalled());
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(getAddedExpressionNames()).toEqual([expectedName]);
    },
  );

  it("removes the attached formula, and generates a new one without it", async () => {
    const { generator, calls } = createGenerator();
    await setup({
      query: createOrdersQueryWithExpression(),
      isEditing: true,
      generator,
    });
    await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.click(
      screen.getByRole("button", { name: "Remove the expression" }),
    );
    expect(
      screen.queryByTestId("ai-prompt-attachment"),
    ).not.toBeInTheDocument();
    await sendPrompt("total minus tax");

    expect(calls[0].request.source).toBeUndefined();
  });

  it("keeps the prompt and the draft when the generated formula doesn't compile, and retries", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview } = await setup({ generator });

    await sendPrompt("total of all orders");
    await act(async () =>
      calls[0].respond({ status: "generated", expression: "Sum([Total])" }),
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The generated expression doesn't work here",
    );
    expect(getPromptInput()).toHaveValue("total of all orders");
    expect(getCode()).toBe("");
    expect(showPreview).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(calls).toHaveLength(2);
  });

  it("keeps the prompt when the request fails", async () => {
    const { generator, calls } = createGenerator();
    await setup({ generator });

    await sendPrompt("add tax to the subtotal");
    await act(async () =>
      calls[0].respond({
        status: "error",
        message: "You don't have access to AI features.",
      }),
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "You don't have access to AI features.",
    );
    expect(getPromptInput()).toHaveValue("add tax to the subtotal");
    expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();
  });

  it("sends one request at a time, and Stop drops its answer", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview } = await setup({ generator });

    await sendPrompt("add tax to the subtotal");
    expect(getPromptInput()).toHaveAttribute("readonly");
    await userEvent.type(getPromptInput(), "{Control>}{Enter}{/Control}");
    expect(calls).toHaveLength(1);

    await userEvent.click(screen.getByRole("button", { name: "Stop" }));
    expect(calls[0].signal.aborted).toBe(true);
    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );

    expect(getCode()).toBe("");
    expect(showPreview).not.toHaveBeenCalled();
    expect(getPromptInput()).toHaveValue("add tax to the subtotal");
    expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();
  });

  it("ignores an answer that arrives after the editor closes", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview, updateQuery } = await setup({ generator });

    await sendPrompt("add tax to the subtotal");
    await userEvent.click(
      screen.getByRole("button", { name: "Close the editor" }),
    );
    expect(calls[0].signal.aborted).toBe(true);
    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );

    expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    expect(showPreview).not.toHaveBeenCalled();
    expect(updateQuery).not.toHaveBeenCalled();
  });

  it("switches to code mode when `=` is typed in an empty prompt", async () => {
    const { generator } = createGenerator();
    await setup({ generator });

    await userEvent.type(getPromptInput(), "=");

    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("textbox", { name: "Prompt for AI" }),
    ).not.toBeInTheDocument();
  });

  it("keeps code typed while AI access loads in code mode", async () => {
    const loading = createGenerator("loading");
    const available = createGenerator("available");
    setupDatabaseEndpoints(createSampleDatabase());
    mockGetBoundingClientRect();
    const query = createOrdersQuery();
    const props = {
      query,
      target: { type: "new" } as const,
      updateQuery: jest.fn<Promise<boolean>, [Lib.Query]>(async () => true),
      showPreview: jest.fn<void, [Lib.Query]>(),
    };
    const { rerender } = renderWithProviders(
      <AiFormulaGeneratorProvider generator={loading.generator}>
        <NotebookEditorProvider>
          <Harness {...props} />
        </NotebookEditorProvider>
      </AiFormulaGeneratorProvider>,
    );
    await screen.findByTestId("expression-editor");
    await pasteText("[Tax]");

    rerender(
      <AiFormulaGeneratorProvider generator={available.generator}>
        <NotebookEditorProvider>
          <Harness {...props} />
        </NotebookEditorProvider>
      </AiFormulaGeneratorProvider>,
    );

    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
    expect(getCode()).toBe("[Tax]");
  });

  it.each([
    ["without a generator", undefined],
    ["when AI is unavailable", createGenerator("unavailable").generator],
  ])("offers only code %s", async (_, generator) => {
    await setup({ generator });

    expect(screen.queryByRole("radiogroup")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("textbox", { name: "Prompt for AI" }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByTestId("custom-expression-query-editor"),
    ).toBeInTheDocument();
  });

  it("moves the keyboard focus to Stop during a request, and back to the prompt after it", async () => {
    const { generator } = createGenerator();
    await setup({ generator });

    await userEvent.type(getPromptInput(), "add tax to the subtotal");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    const stopButton = await screen.findByRole("button", { name: "Stop" });
    expect(stopButton).toHaveFocus();

    await userEvent.click(stopButton);
    await waitFor(() => expect(getPromptInput()).toHaveFocus());
  });

  it("applies the formula on Mod+Enter in the prompt when the button shows Done", async () => {
    const { generator, calls } = createGenerator();
    const { updateQuery, getAddedExpressionNames } = await setup({
      generator,
    });
    await sendPrompt("add tax to the subtotal");
    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
      }),
    );
    await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();
    await userEvent.type(getPromptInput(), "{Control>}{Enter}{/Control}");

    await waitFor(() => expect(updateQuery).toHaveBeenCalled());
    expect(calls).toHaveLength(1);
    expect(getAddedExpressionNames()).toEqual(["Subtotal + Tax"]);
  });

  it("runs the attached formula on Mod+Enter in an empty prompt", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview } = await setup({
      query: createOrdersQueryWithExpression(),
      isEditing: true,
      generator,
    });
    await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.type(getPromptInput(), "{Control>}{Enter}{/Control}");

    await waitFor(() => expect(showPreview).toHaveBeenCalled());
    expect(calls).toHaveLength(0);
    expect(
      screen.getByRole("radio", { name: "Write an expression", checked: true }),
    ).toBeInTheDocument();
  });

  it("keeps the prompt and the draft when the question changes while AI answers", async () => {
    const { generator, calls } = createGenerator();
    const { showPreview, changeQuery } = await setup({ generator });

    await sendPrompt("add tax to the subtotal");
    changeQuery(createOrdersQueryWithExpression());
    await act(async () =>
      calls[0].respond({
        status: "generated",
        expression: "[Subtotal] + [Tax]",
        name: "Total with tax",
      }),
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The question changed while AI was answering. Try again.",
    );
    expect(getPromptInput()).toHaveValue("add tax to the subtotal");
    expect(getCode()).toBe("");
    expect(showPreview).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(calls).toHaveLength(2);
  });

  it("switches the mode with the arrow keys, from one tab stop", async () => {
    const { generator } = createGenerator();
    await setup({ generator });
    const aiRadio = screen.getByRole("radio", { name: "Ask AI" });
    const codeRadio = screen.getByRole("radio", {
      name: "Write an expression",
    });
    expect(aiRadio).toHaveAttribute("tabindex", "0");
    expect(codeRadio).toHaveAttribute("tabindex", "-1");

    act(() => aiRadio.focus());
    await userEvent.keyboard("{ArrowDown}");
    expect(codeRadio).toBeChecked();
    expect(codeRadio).toHaveAttribute("tabindex", "0");
    await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());

    act(() => codeRadio.focus());
    await userEvent.keyboard("{ArrowUp}");
    expect(aiRadio).toBeChecked();
  });

  describe("list of expressions", () => {
    it("hides the completions and the list button in Ask AI mode, and keeps an open list", async () => {
      const { generator } = createGenerator();
      await setup({ generator });

      await userEvent.click(
        screen.getByRole("radio", { name: "Write an expression" }),
      );
      await waitFor(() => expect(getEditorView().contentDOM).toHaveFocus());
      await userEvent.click(
        screen.getByRole("button", { name: "Open list of expressions" }),
      );
      await focusEditor();
      await typeText("coa");
      await waitForCompletions();

      await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));

      expect(
        screen.getByRole("radio", { name: "Ask AI", checked: true }),
      ).toBeInTheDocument();
      expect(completionStatus(getEditorView().state)).toBeNull();
      expect(
        screen.queryByTestId("custom-expression-editor-suggestions"),
      ).not.toBeInTheDocument();
      expect(
        within(screen.getByTestId("expression-editor")).queryByRole("button", {
          name: "Close list of expressions",
        }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByLabelText("Search the list of expressions"),
      ).toBeInTheDocument();
      expect(screen.getByTestId("ai-prompt-attachment")).toHaveTextContent(
        "= coa",
      );
    });

    it("shows function details in Ask AI mode, and inserts a snippet into the code with its first column selected", async () => {
      const { generator, calls } = createGenerator();
      const { updateQuery, showPreview } = await setup({
        query: createOrdersQueryWithExpression(),
        isEditing: true,
        generator,
      });
      await waitFor(() => expect(getCode()).toBe("[Subtotal] + [Tax]"));
      await setCursorPosition(getCode().length);
      await pasteText(" + ");
      await userEvent.click(
        screen.getByRole("button", { name: "Open list of expressions" }),
      );
      await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
      await userEvent.type(getPromptInput(), "count the characters");
      const sidePanel = within(screen.getByTestId("side-panel"));

      await userEvent.click(sidePanel.getByText("coalesce"));
      expect(
        sidePanel.getByLabelText("Back to the list of expressions"),
      ).toBeInTheDocument();
      expect(getPromptInput()).toHaveValue("count the characters");
      expect(screen.getByTestId("ai-prompt-attachment")).toHaveTextContent(
        "= [Subtotal] + [Tax] +",
      );

      await userEvent.click(
        sidePanel.getByLabelText("Back to the list of expressions"),
      );
      await userEvent.click(sidePanel.getByText("Snippets"));
      await userEvent.click(sidePanel.getByText("Count characters"));

      expect(
        screen.getByRole("radio", {
          name: "Write an expression",
          checked: true,
        }),
      ).toBeInTheDocument();
      expect(getCode()).toBe("[Subtotal] + [Tax] + length([Text])");
      const view = getEditorView();
      const { from, to } = view.state.selection.main;
      expect(view.state.sliceDoc(from, to)).toBe("[Text]");
      expect(view.contentDOM).toHaveFocus();
      expect(
        sidePanel.getByLabelText("Search the list of expressions"),
      ).toBeInTheDocument();

      await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
      expect(getPromptInput()).toHaveValue("count the characters");
      expect(calls).toHaveLength(0);
      expect(showPreview).not.toHaveBeenCalled();
      expect(updateQuery).not.toHaveBeenCalled();
    });
    it("stops a request when a snippet is inserted, and keeps the snippet", async () => {
      const { generator, calls } = createGenerator();
      await setup({ generator });
      await userEvent.click(
        screen.getByRole("radio", { name: "Write an expression" }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Open list of expressions" }),
      );
      await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
      await sendPrompt("count the characters");
      const sidePanel = within(screen.getByTestId("side-panel"));

      await userEvent.click(sidePanel.getByText("Snippets"));
      await userEvent.click(sidePanel.getByText("Count characters"));
      expect(calls[0].signal.aborted).toBe(true);
      await act(async () =>
        calls[0].respond({
          status: "generated",
          expression: "[Subtotal] + [Tax]",
        }),
      );

      expect(getCode()).toBe("length([Text])");
      expect(
        screen.getByRole("radio", {
          name: "Write an expression",
          checked: true,
        }),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();
    });
  });
});
