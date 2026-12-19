jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  createProductsQuery,
  getEditorValue,
  pressKey,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
} from "metabase-types/api/mocks";
import {
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  type AiFormulaResult,
  type AiFormulaGenerator,
  AiFormulaGeneratorProvider,
} from "../../AiFormulaGeneratorProvider";
import { Notebook } from "../Notebook";

registerVisualizations();

type SetupOpts = {
  query?: Lib.Query;
  getDataset?: () => Dataset;
  isNewColumn?: boolean;
};

async function setup({
  query = createProductsQuery(),
  getDataset = () => createMockDataset(),
  isNewColumn = true,
}: SetupOpts = {}) {
  const respond: ((result: AiFormulaResult) => void)[] = [];
  const generator: AiFormulaGenerator = {
    access: "available",
    generate: () => {
      const response = defer<AiFormulaResult>();
      respond.push(response.resolve);
      return response.promise;
    },
  };
  const updateQuestion = jest.fn(async (_question: Question) => undefined);
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(() => getDataset());
  mockGetBoundingClientRect();

  const question = new Question(createMockCard(), SAMPLE_METADATA).setQuery(
    query,
  );
  renderWithProviders(
    <AiFormulaGeneratorProvider generator={generator}>
      <Notebook
        question={question}
        reportTimezone="UTC"
        isDirty={false}
        isRunnable={false}
        isResultDirty={false}
        hasVisualizeButton={false}
        runQuestionQuery={async () => undefined}
        updateQuestion={updateQuestion}
      />
    </AiFormulaGeneratorProvider>,
  );
  if (isNewColumn) {
    await userEvent.click(
      screen.getByRole("button", { name: "Custom column" }),
    );
  }

  async function answer(result: AiFormulaResult) {
    await act(async () => checkNotNull(respond.at(-1))(result));
  }

  async function getAddedNames() {
    await userEvent.click(await screen.findByRole("button", { name: "Done" }));
    await waitFor(() => expect(updateQuestion).toHaveBeenCalled());
    const [nextQuestion] = checkNotNull(updateQuestion.mock.lastCall);
    const query = nextQuestion.query();
    return Lib.expressions(query, -1).map(
      (expression) => Lib.displayInfo(query, -1, expression).displayName,
    );
  }

  return { respond, updateQuestion, answer, getAddedNames };
}

async function sendPrompt(prompt: string) {
  const input = await screen.findByRole("textbox", { name: "Prompt for AI" });
  await userEvent.type(input, prompt);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
}

function getPreviewRequests() {
  return fetchMock.callHistory
    .calls("path:/api/dataset", { method: "POST" })
    .map((call) => String(call.options.body));
}

describe("Notebook > custom column editor > Ask AI names", () => {
  it("names a new column as AI suggests in the pill, the preview and the question", async () => {
    const { answer, getAddedNames } = await setup();

    await sendPrompt("price after a 10% discount");
    await answer({
      status: "generated",
      expression: "[Price] * 0.9",
      name: "Discounted price",
    });

    expect(
      await screen.findByRole("group", { name: "Discounted price" }),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(getPreviewRequests().at(-1)).toContain('"Discounted price"'),
    );
    expect(await getAddedNames()).toEqual(["Discounted price"]);
  });

  it("makes a name that AI suggests unique among the columns", async () => {
    const { answer, getAddedNames } = await setup();

    await sendPrompt("double the price");
    await answer({
      status: "generated",
      expression: "[Price] * 2",
      name: "Price",
    });

    expect(await getAddedNames()).toEqual(["Price (1)"]);
  });

  it("keeps a name that the user gives the new column while AI answers", async () => {
    const { answer, getAddedNames } = await setup();

    await sendPrompt("price after a 10% discount");
    await userEvent.dblClick(screen.getByText("Untitled"));
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Untitled" }),
      "Sale price{Enter}",
    );
    await answer({
      status: "generated",
      expression: "[Price] * 0.9",
      name: "Discounted price",
    });

    await waitFor(() => expect(getEditorValue()).toBe("[Price] * 0.9"));
    expect(
      screen.getByRole("group", { name: "Sale price" }),
    ).toBeInTheDocument();
    expect(getPreviewRequests().at(-1)).toContain('"Sale price"');
    expect(await getAddedNames()).toEqual(["Sale price"]);
  });

  it("names a new column after its formula when AI suggests no name", async () => {
    const { answer, getAddedNames } = await setup();

    await sendPrompt("price plus rating");
    await answer({
      status: "generated",
      expression: "[Price] + [Rating]",
      name: "  ",
    });

    expect(
      await screen.findByRole("group", { name: "Price + Rating" }),
    ).toBeInTheDocument();
    expect(await getAddedNames()).toEqual(["Price + Rating"]);
  });

  it("doesn't rename the new column after a stopped or an invalid answer", async () => {
    const { respond, answer, updateQuestion } = await setup();

    await sendPrompt("price after a 10% discount");
    await userEvent.click(screen.getByRole("button", { name: "Stop" }));
    await answer({
      status: "generated",
      expression: "[Price] * 0.9",
      name: "Discounted price",
    });
    expect(screen.getByRole("group", { name: "Untitled" })).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(respond).toHaveLength(2);
    await answer({
      status: "generated",
      expression: "Sum([Price])",
      name: "Total price",
    });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The generated expression doesn't work here",
    );
    expect(screen.getByRole("group", { name: "Untitled" })).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });
});

function createProductsQueryWithDiscount() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        expressions: [
          {
            name: "Discounted price",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "PRICE" },
                { type: "literal", value: 0.9 },
              ],
            },
          },
        ],
      },
    ],
  });
}

function createDiscountDataset() {
  const discountedPrice = createMockColumn({
    name: "Discounted price",
    display_name: "Discounted price",
    field_ref: ["expression", "Discounted price"],
    source: "fields",
  });
  return createMockDataset({ data: { cols: [discountedPrice], rows: [[9]] } });
}

describe("Notebook > custom column editor > unsent Ask AI prompt", () => {
  const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

  async function openDiscountedPrice() {
    await userEvent.click(getPill());
    await waitFor(() => expect(getEditorValue()).toBe("[Price] * 0.9"));
    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
  }

  function getPill() {
    return within(screen.getByTestId("step-expression-0-0")).getByText(
      "Discounted price",
    );
  }

  function getPromptInput() {
    return screen.getByRole("textbox", { name: "Prompt for AI" });
  }

  it("asks before the open pill or Escape drops an unsent prompt, and keeps it on Keep editing", async () => {
    const { updateQuestion } = await setup({
      query: createProductsQueryWithDiscount(),
      isNewColumn: false,
    });
    await openDiscountedPrice();
    await userEvent.type(getPromptInput(), "round it");

    await userEvent.click(getPill());
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(getPromptInput()).toHaveValue("round it");

    await userEvent.click(
      screen.getByRole("radio", { name: "Write an expression" }),
    );
    await pressKey("Escape");
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    await openDiscountedPrice();
    expect(getPromptInput()).toHaveValue("");
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("asks while AI answers, and closes at once after an answer that keeps the formula", async () => {
    const { answer, updateQuestion } = await setup({
      query: createProductsQueryWithDiscount(),
      isNewColumn: false,
    });
    await openDiscountedPrice();
    await sendPrompt("keep the discount");

    await userEvent.click(getPill());
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    await answer({ status: "generated", expression: "[Price] * 0.9" });
    expect(
      await screen.findByRole("radio", {
        name: "Write an expression",
        checked: true,
      }),
    ).toBeInTheDocument();

    await userEvent.click(getPill());

    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("asks before the pill of a new column drops its prompt or a pending answer, and ignores the answer after Discard", async () => {
    const { answer, updateQuestion } = await setup();
    const clickDraftPill = () =>
      userEvent.click(
        within(screen.getByTestId("step-expression-0-0")).getByText("Untitled"),
      );
    await userEvent.type(
      await screen.findByRole("textbox", { name: "Prompt for AI" }),
      "add tax as well",
    );

    await clickDraftPill();
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(getPromptInput()).toHaveValue("add tax as well");

    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    await clickDraftPill();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    await answer({ status: "generated", expression: "[Price] * 1.1" });

    expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    expect(getPreviewRequests()).toHaveLength(0);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("closes on Escape without asking when only an answered prompt is left, and keeps Run available", async () => {
    const { answer } = await setup();
    await sendPrompt("price after a 10% discount");
    await answer({ status: "generated", expression: "[Price] * 0.9" });
    await userEvent.click(
      await screen.findByRole("radio", { name: "Ask AI", checked: false }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Remove the expression" }),
    );
    expect(screen.getByRole("button", { name: "Run" })).toBeEnabled();

    await userEvent.type(getPromptInput(), "{Escape}");

    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
  });
});

describe("Notebook > custom column editor > Ask AI context", () => {
  it("clears the attached formula and closes the preview, and keeps the prompt and the applied column", async () => {
    const { updateQuestion } = await setup({
      query: createProductsQueryWithDiscount(),
      isNewColumn: false,
    });
    await userEvent.click(screen.getByText("Discounted price"));
    await waitFor(() => expect(getEditorValue()).toBe("[Price] * 0.9"));
    await pressKey("Enter", { modKey: true });
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.type(
      screen.getByRole("textbox", { name: "Prompt for AI" }),
      "round it",
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Remove the expression" }),
    );

    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("ai-prompt-attachment"),
    ).not.toBeInTheDocument();
    expect(getEditorValue()).toBe("");
    expect(screen.getByRole("textbox", { name: "Prompt for AI" })).toHaveValue(
      "round it",
    );
    expect(
      screen.getByRole("group", { name: "Discounted price" }),
    ).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("shows the applied column as current when the preview opens again after the attached formula is removed", async () => {
    await setup({
      query: createProductsQueryWithDiscount(),
      getDataset: createDiscountDataset,
      isNewColumn: false,
    });
    await userEvent.click(screen.getByText("Discounted price"));
    await waitFor(() => expect(getEditorValue()).toBe("[Price] * 0.9"));
    await pressKey("Enter", { modKey: true });
    await screen.findByTestId("custom-column-preview-table");
    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.click(
      screen.getByRole("button", { name: "Remove the expression" }),
    );

    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );

    expect(
      await screen.findByTestId("custom-column-preview-table"),
    ).toHaveTextContent("Discounted price");
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();
  });
});
