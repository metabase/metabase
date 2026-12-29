jest.unmock("@uiw/react-codemirror");

import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type { SSEEvent } from "metabase/api/ai-streaming/sse-types";
import { MetabotProvider } from "metabase/metabot/context";
import {
  erroredResponse,
  incompleteResponse,
  mockAgentEndpoint,
} from "metabase/metabot/tests/utils";
import { getMetadata } from "metabase/metadata-store";
import { NativeQueryEditor } from "metabase/querying/components/NativeQueryEditor/NativeQueryEditor";
import { NATIVE_EDITOR_ICON_SIZE } from "metabase/querying/components/NativeQueryEditor/NativeQueryEditorActionButtons/NativeQueryEditorActionButtons";
import { checkNotNull } from "metabase/utils/types";
import type Question from "metabase-lib/v1/Question";
import {
  createMockCard,
  createMockDatabase,
  createMockNativeDatasetQuery,
  createMockUser,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { MetabotPromptButton } from "../MetabotPromptButton";

import { useInlineSQLPrompt } from "./useInlineSQLPrompt";

jest.mock(
  "metabase/querying/components/NativeQueryEditor/use-notebook-screen-size",
  () => ({
    useNotebookScreenSize: jest.fn(() => "large"),
  }),
);

const TEST_DB = createSampleDatabase();

const OTHER_DB = createMockDatabase({ id: 2, name: "Other Database" });

const TEST_CARD = createMockCard({
  dataset_query: createMockNativeDatasetQuery({
    database: TEST_DB.id,
    native: { query: "SELECT 1" },
  }),
});

const TEXT_ONLY_RESPONSE: SSEEvent[] = [
  { type: "text-start", id: "t1" },
  { type: "text-delta", id: "t1", delta: "I can help with that!" },
  { type: "text-end", id: "t1" },
];

const GENERIC_ERROR =
  "Sorry, I ran into an error. Could you please try that again?";

const textBlock = (text: string): SSEEvent[] => [
  { type: "text-start", id: text },
  { type: "text-delta", id: text, delta: text },
  { type: "text-end", id: text },
];

const toolCall = (
  toolName: string,
  result: { output: string } | { errorText: string },
  toolCallId = toolName,
): SSEEvent[] => [
  {
    type: "tool-input-available",
    toolCallId,
    toolName,
    input: {},
  },
  "output" in result
    ? { type: "tool-output-available", toolCallId, ...result }
    : { type: "tool-output-error", toolCallId, ...result },
];

const NARRATION = textBlock("I'll look up the tables.");
const NOTICE = textBlock("I stopped.");
const FAILED_SEARCH = toolCall("search", { errorText: "Search failed" });
const CLARIFICATION = toolCall("ask_for_sql_clarification", {
  output: "Which date column?",
});

function TestEditor({ question }: { question: Question }) {
  const [currentQuestion, setCurrentQuestion] = useState(question);
  const {
    extensions,
    portalElement,
    togglePrompt,
    isPromptOpen,
    proposedQuestion,
  } = useInlineSQLPrompt(currentQuestion, "qb");
  const query = checkNotNull(currentQuestion.legacyNativeQuery());

  return (
    <>
      <NativeQueryEditor
        question={currentQuestion}
        query={query}
        setDatasetQuery={(nextQuery) =>
          setCurrentQuestion(
            currentQuestion.setDatasetQuery(nextQuery.datasetQuery()),
          )
        }
        isNativeEditorOpen
        isInitiallyOpen
        extensions={extensions}
      >
        <NativeQueryEditor.TopBar>
          <NativeQueryEditor.Sidebar
            promptButton={
              <MetabotPromptButton
                size={NATIVE_EDITOR_ICON_SIZE}
                isPromptInputOpen={isPromptOpen}
                onClick={togglePrompt}
              />
            }
          />
        </NativeQueryEditor.TopBar>
      </NativeQueryEditor>
      {portalElement}
      <output data-testid="proposed-sql">
        {proposedQuestion?.legacyNativeQuery()?.queryText()}
      </output>
    </>
  );
}

function setup({ isMetabotEnabled = true } = {}) {
  setupEnterprisePlugins();
  setupDatabasesEndpoints([TEST_DB, OTHER_DB]);
  setupUserMetabotPermissionsEndpoint();
  setupCollectionsEndpoints({ collections: [] });
  setupNativeQuerySnippetEndpoints();
  setupSearchEndpoints([]);

  const state = createMockState({
    settings: mockSettings({
      "metabot-enabled?": isMetabotEnabled,
      "llm-metabot-configured?": true,
    }),
    currentUser: createMockUser(),
    entities: createMockEntitiesState({
      databases: [TEST_DB, OTHER_DB],
      questions: [TEST_CARD],
    }),
  });
  const question = checkNotNull(getMetadata(state).question(TEST_CARD.id));

  renderWithProviders(
    <MetabotProvider>
      <TestEditor question={question} />
    </MetabotProvider>,
    { storeInitialState: state },
  );
}

async function sendPrompt(text: string) {
  await userEvent.click(await screen.findByLabelText("Ask Metabot"));
  const prompt = await screen.findByTestId("metabot-inline-sql-prompt");
  await userEvent.type(within(prompt).getByRole("textbox"), text);
  await userEvent.click(
    within(prompt).getByTestId("metabot-inline-sql-generate"),
  );
  return prompt;
}

async function changeDatabase() {
  await userEvent.click(screen.getByTestId("selected-database"));
  await userEvent.click(await screen.findByText(OTHER_DB.name));
  expect(screen.getByTestId("selected-database")).toHaveTextContent(
    OTHER_DB.name,
  );
}

describe("useInlineSQLPrompt", () => {
  it("toggles the inline prompt open and closed", async () => {
    setup();

    expect(await screen.findByText("SELECT")).toBeInTheDocument();
    const button = await screen.findByLabelText("Ask Metabot");
    expect(button).toHaveAttribute("aria-pressed", "false");
    expect(
      screen.queryByTestId("metabot-inline-sql-prompt"),
    ).not.toBeInTheDocument();

    await userEvent.click(button);
    expect(
      await screen.findByTestId("metabot-inline-sql-prompt"),
    ).toBeInTheDocument();
    expect(button).toHaveAttribute("aria-pressed", "true");

    await userEvent.click(button);
    await waitFor(() => {
      expect(
        screen.queryByTestId("metabot-inline-sql-prompt"),
      ).not.toBeInTheDocument();
    });
    expect(button).toHaveAttribute("aria-pressed", "false");

    await userEvent.click(button);
    await userEvent.click(
      await screen.findByTestId("metabot-inline-sql-cancel"),
    );
    await waitFor(() => {
      expect(
        screen.queryByTestId("metabot-inline-sql-prompt"),
      ).not.toBeInTheDocument();
    });
    expect(button).toHaveAttribute("aria-pressed", "false");
  });

  it("shows the agent's reply when the response has no SQL", async () => {
    mockAgentEndpoint({ events: TEXT_ONLY_RESPONSE });
    setup();

    const prompt = await sendPrompt("do something");

    await waitFor(() =>
      expect(
        within(prompt).getByTestId("metabot-inline-sql-error"),
      ).toHaveTextContent("I can help with that!"),
    );
    expect(screen.getByTestId("proposed-sql")).toBeEmptyDOMElement();
  });

  it.each<{ name: string; events: SSEEvent[]; message: string | RegExp }>([
    {
      name: "only the text after the last tool call",
      events: [...NARRATION, ...FAILED_SEARCH, ...NOTICE],
      message: /^I stopped\.$/,
    },
    {
      name: "the reply when reasoning follows it",
      events: [
        ...NOTICE,
        { type: "reasoning-start", id: "r1" },
        { type: "reasoning-delta", id: "r1", delta: "Done." },
        { type: "reasoning-end", id: "r1" },
      ],
      message: /^I stopped\.$/,
    },
    {
      name: "the question when Metabot asks for clarification",
      events: [...NARRATION, ...CLARIFICATION],
      message: /^Which date column\?$/,
    },
    {
      name: "the question and the notice when another tool fails",
      events: [...CLARIFICATION, ...FAILED_SEARCH, ...NOTICE],
      message: /^Which date column\? I stopped\.$/,
    },
    {
      name: "the question when a later clarification call fails",
      events: [
        ...CLARIFICATION,
        ...toolCall(
          "ask_for_sql_clarification",
          { errorText: "No question" },
          "second-question",
        ),
      ],
      message: /^Which date column\?$/,
    },
    {
      name: "the closing text when the clarification call fails",
      events: [
        ...NARRATION,
        ...toolCall("ask_for_sql_clarification", { errorText: "No question" }),
        ...NOTICE,
      ],
      message: /^I stopped\.$/,
    },
    {
      name: "the generic error when no text follows the last tool call",
      events: [...NARRATION, ...FAILED_SEARCH],
      message: GENERIC_ERROR,
    },
    {
      name: "the generic error when the stream fails after partial text",
      events: [...TEXT_ONLY_RESPONSE, ...erroredResponse],
      message: GENERIC_ERROR,
    },
    {
      name: "the generic error when the reply is cut off",
      events: incompleteResponse("length"),
      message: GENERIC_ERROR,
    },
  ])("shows $name", async ({ events, message }) => {
    mockAgentEndpoint({ events });
    setup();

    const prompt = await sendPrompt("do something");

    await waitFor(() =>
      expect(
        within(prompt).getByTestId("metabot-inline-sql-error"),
      ).toHaveTextContent(message),
    );
  });

  it("clears the question when the database changes", async () => {
    mockAgentEndpoint({ events: CLARIFICATION });
    setup();

    await sendPrompt("do something");
    expect(await screen.findByText("Which date column?")).toBeInTheDocument();

    await changeDatabase();
    expect(screen.getByTestId("metabot-inline-sql-prompt")).toBeInTheDocument();
    expect(screen.queryByText("Which date column?")).not.toBeInTheDocument();
  });

  it("ignores a question that arrives after the database changes", async () => {
    const agent = mockAgentEndpoint({
      events: CLARIFICATION,
      waitForResponse: true,
    });
    setup();

    const prompt = await sendPrompt("count orders");
    expect(
      await within(prompt).findByTestId("metabot-inline-sql-generating"),
    ).toBeInTheDocument();
    await changeDatabase();
    agent.sendResponse();

    await expect(
      screen.findByText("Which date column?", {}, { timeout: 500 }),
    ).rejects.toThrow();
    expect(screen.getByTestId("metabot-inline-sql-prompt")).toBeInTheDocument();
  });

  it("does not repeat the previous reply after a slash command", async () => {
    const agent = mockAgentEndpoint({ events: TEXT_ONLY_RESPONSE });
    setup();

    const prompt = await sendPrompt("do something");
    expect(
      await within(prompt).findByText("I can help with that!"),
    ).toBeInTheDocument();

    // userEvent.type drops characters when it replaces the text of this editor
    const editor = within(prompt).getByRole("textbox");
    fireEvent.input(editor, { target: { textContent: "/debug" } });
    await waitFor(() => expect(editor).toHaveTextContent(/^\/debug$/));
    await userEvent.click(
      within(prompt).getByTestId("metabot-inline-sql-generate"),
    );

    await waitFor(() =>
      expect(
        within(prompt).queryByText("I can help with that!"),
      ).not.toBeInTheDocument(),
    );
    expect(await within(prompt).findByText(GENERIC_ERROR)).toBeInTheDocument();
    expect(agent).toHaveBeenCalledTimes(1);
  });

  it("shows an error when the response has neither SQL nor a reply", async () => {
    mockAgentEndpoint({ events: [] });
    setup();

    const prompt = await sendPrompt("do something");

    await waitFor(() =>
      expect(
        within(prompt).getByTestId("metabot-inline-sql-error"),
      ).toHaveTextContent(GENERIC_ERROR),
    );
    expect(screen.getByTestId("proposed-sql")).toBeEmptyDOMElement();
  });

  it("does not render when metabot is not enabled", async () => {
    setup({ isMetabotEnabled: false });

    expect(await screen.findByLabelText("Auto-format")).toBeInTheDocument();
    expect(screen.queryByLabelText("Ask Metabot")).not.toBeInTheDocument();
  });
});
