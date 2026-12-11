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
} from "__support__/ui";
import {
  createProductsQuery,
  getEditorValue,
} from "metabase/querying/components/expressions/ExpressionWidget/tests/setup";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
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
  getDataset?: () => Dataset | Promise<Dataset>;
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

describe("Notebook > custom column editor > Ask AI context", () => {
  it("clears the attached formula and closes the preview without changing the question, and a pending preview doesn't open it again", async () => {
    const pendingPreview = defer<Dataset>();
    const { updateQuestion } = await setup({
      query: createProductsQueryWithDiscount(),
      getDataset: () => pendingPreview.promise,
      isNewColumn: false,
    });
    await userEvent.click(screen.getByText("Discounted price"));
    await waitFor(() => expect(getEditorValue()).toBe("[Price] * 0.9"));
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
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

    await act(async () => pendingPreview.resolve(createMockDataset()));
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
    expect(
      screen.getByRole("group", { name: "Discounted price" }),
    ).toBeInTheDocument();
    expect(updateQuestion).not.toHaveBeenCalled();
  });
});
