import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import {
  setupDatabaseEndpoints,
  setupGenerateCustomExpressionEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { GenerateCustomExpressionResponse } from "metabase-types/api";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QuestionFiltersHeader } from "./QuestionFiltersHeader";

const metadata = createMockMetadata({ databases: [createSampleDatabase()] });

const CUSTOM_FILTER_NAME = "Subtotal + Tax is greater than 100";
const SIBLING_FILTER_NAME = "Quantity is greater than 2";
const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

function createQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "QUANTITY" },
              { type: "literal", value: 2 },
            ],
          },
          {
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
          },
        ],
      },
    ],
  });
}

type SetupOpts = {
  hasNlqAccess?: boolean;
  generated?: GenerateCustomExpressionResponse;
};

function setup({
  hasNlqAccess = true,
  generated = { expression: "[Subtotal] + [Tax] > 200", name: "Big orders" },
}: SetupOpts = {}) {
  // built before the store, because loading the test helpers resets the mocked settings
  const initialQuery = createQuery();
  const onChange = jest.fn<void, [Lib.Query]>();
  setupDatabaseEndpoints(createSampleDatabase());
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions({
      "metabot-nlq": hasNlqAccess ? "yes" : "no",
    }),
  );
  setupGenerateCustomExpressionEndpoint(generated);

  function ChartFilters() {
    const [query, setQuery] = useState(initialQuery);
    const question = Question.create({
      metadata,
      dataset_query: Lib.toJsQuery(query),
    });
    return (
      <QuestionFiltersHeader
        question={question}
        expanded
        updateQuestion={(nextQuestion) => {
          const nextQuery = nextQuestion.query();
          setQuery(nextQuery);
          onChange(nextQuery);
        }}
      />
    );
  }

  renderWithProviders(<ChartFilters />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "metabot-enabled?": true,
        "llm-metabot-configured?": true,
        "llm-mini-model-configured?": true,
      }),
    }),
  });

  function getFilterNames() {
    const [query] = onChange.mock.lastCall ?? [];
    return query
      ? Lib.filters(query, 0).map(
          (filter) => Lib.displayInfo(query, 0, filter).displayName,
        )
      : [];
  }

  async function getGenerateRequest(): Promise<unknown> {
    const call = fetchMock.callHistory.lastCall(
      "path:/api/custom-expression/generate",
    );
    return JSON.parse(String(await call?.request?.text()));
  }

  return { onChange, getFilterNames, getGenerateRequest };
}

async function openCustomFilter() {
  await userEvent.click(screen.getByText(CUSTOM_FILTER_NAME));
  const input = await screen.findByTestId("custom-expression-query-editor");
  await waitFor(() => expect(input).toHaveValue("[Subtotal] + [Tax] > 100"));
  return input;
}

async function replaceCode(input: HTMLElement, code: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(code);
}

function getGenerateCalls() {
  return fetchMock.callHistory.calls("path:/api/custom-expression/generate");
}

async function askAi(prompt: string) {
  await userEvent.click(await screen.findByRole("radio", { name: "Ask AI" }));
  await userEvent.type(
    screen.getByRole("textbox", { name: "Prompt for AI" }),
    prompt,
  );
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
}

describe("QuestionFiltersHeader > unsent Ask AI prompt in a custom filter pill", () => {
  const PROMPT = "Only large orders in December";

  async function typeUnsentPrompt() {
    await openCustomFilter();
    await userEvent.click(await screen.findByRole("radio", { name: "Ask AI" }));
    const prompt = screen.getByRole("textbox", { name: "Prompt for AI" });
    await userEvent.type(prompt, PROMPT);
    return prompt;
  }

  it("should ask on Escape before it drops an unsent prompt, and keep the prompt on Keep editing", async () => {
    const { onChange } = setup();
    const prompt = await typeUnsentPrompt();

    await userEvent.keyboard("{Escape}");
    const modal = await screen.findByRole("dialog", {
      name: CLOSE_MODAL_TITLE,
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Keep editing" }),
    );

    expect(prompt).toHaveValue(PROMPT);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask on Back before it drops an unsent prompt, and go to the column list on Discard", async () => {
    const { onChange } = setup();
    await typeUnsentPrompt();

    await userEvent.click(
      screen.getByRole("button", { name: "Back to the list of columns" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    expect(await screen.findByPlaceholderText("Find...")).toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask before a click on another pill drops an unsent prompt", async () => {
    const { onChange } = setup();
    const prompt = await typeUnsentPrompt();

    await userEvent.click(screen.getByText(SIBLING_FILTER_NAME));

    expect(
      await screen.findByRole("dialog", { name: CLOSE_MODAL_TITLE }),
    ).toBeInTheDocument();
    expect(prompt).toHaveValue(PROMPT);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should close on Escape without asking when the prompt is blank", async () => {
    const { onChange } = setup();
    await openCustomFilter();
    await userEvent.click(await screen.findByRole("radio", { name: "Ask AI" }));

    await userEvent.keyboard("{Escape}");

    await waitFor(() =>
      expect(
        screen.queryByRole("textbox", { name: "Prompt for AI" }),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.queryByRole("dialog", { name: CLOSE_MODAL_TITLE }),
    ).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });
});

describe("QuestionFiltersHeader > Ask AI in a custom filter pill", () => {
  it("should revise the opened filter with AI, ask on Escape, and apply it only on Done", async () => {
    const { onChange, getFilterNames, getGenerateRequest } = setup();
    const input = await openCustomFilter();

    await askAi("only big orders");

    expect(input).toHaveValue("[Subtotal] + [Tax] > 200");
    expect(
      screen.getByRole("radio", { name: "Write an expression" }),
    ).toBeChecked();
    expect(await getGenerateRequest()).toMatchObject({
      mode: "filter",
      prompt: "only big orders",
      source: "[Subtotal] + [Tax] > 100",
      columns: expect.arrayContaining([{ name: "[Subtotal]", type: "number" }]),
    });
    expect(onChange).not.toHaveBeenCalled();

    await userEvent.click(input);
    await userEvent.keyboard("{Escape}");
    const modal = await screen.findByRole("dialog", {
      name: CLOSE_MODAL_TITLE,
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Keep editing" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    expect(getFilterNames()).toEqual([
      SIBLING_FILTER_NAME,
      "Subtotal + Tax is greater than 200",
    ]);
  });

  it("should keep the filter and show an error when AI answers with an expression that isn't a filter", async () => {
    const { onChange } = setup({
      generated: { expression: "[Subtotal] + [Tax]", name: "Total" },
    });
    const input = await openCustomFilter();

    await askAi("the total");

    expect(
      await screen.findByText(/The generated expression doesn't work here/),
    ).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Prompt for AI" })).toHaveValue(
      "the total",
    );
    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should show the code and its error when Done fails from an empty Ask AI prompt, and apply the fixed code once", async () => {
    const { onChange, getFilterNames } = setup();
    const input = await openCustomFilter();
    await replaceCode(input, "[Total] +");

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(
      screen.getByRole("radio", { name: "Write an expression" }),
    ).toBeChecked();
    expect(input).toHaveValue("[Total] +");
    expect(getGenerateCalls()).toHaveLength(0);
    expect(onChange).not.toHaveBeenCalled();

    await replaceCode(input, "[Total] > 300");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    expect(getFilterNames()).toEqual([
      SIBLING_FILTER_NAME,
      "Total is greater than 300",
    ]);
  });

  it("should keep a sent prompt when Done fails in Ask AI mode", async () => {
    const { onChange } = setup();
    const input = await openCustomFilter();
    await askAi("only big orders");
    await replaceCode(input, "[Subtotal] +");

    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] +");
    await userEvent.click(screen.getByRole("radio", { name: "Ask AI" }));
    expect(screen.getByRole("textbox", { name: "Prompt for AI" })).toHaveValue(
      "only big orders",
    );
    expect(getGenerateCalls()).toHaveLength(1);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should offer only code without AI access", async () => {
    setup({ hasNlqAccess: false });
    await openCustomFilter();

    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();
    expect(
      screen.queryByRole("radio", { name: "Ask AI" }),
    ).not.toBeInTheDocument();
  });
});
