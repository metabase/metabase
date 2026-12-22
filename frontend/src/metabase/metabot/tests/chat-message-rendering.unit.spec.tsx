import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";

import {
  createMockMetabotChainOfThoughtPart,
  createMockMetabotConversationDetail,
  createMockMetabotMessage,
  createMockMetabotTextMessage,
  createMockMetabotTextPart,
  createMockMetabotToolCallPart,
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDocumentEndpoints,
  setupGetMetabotConversationEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { METABOT_ERR_MSG } from "metabase/metabot/constants";
import type {
  MetabotIncompleteFinishReason,
  MetabotMessage,
  MetabotMessageStatus,
} from "metabase/metabot/state";
import { getMetabotInitialState } from "metabase/metabot/state/reducer-utils";
import {
  assertConversation,
  continueResponseButton,
  conversationIdForAgent,
  enterChatMessage,
  input,
  queryContinueResponseButton,
  setup as renderMetabotChat,
  thumbsDown,
  thumbsUp,
  updateTestConversation,
} from "metabase/metabot/tests/utils";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockCollection,
  createMockDocument,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  AgentMessage,
  Messages,
} from "../components/MetabotChat/MetabotChatMessage";

registerVisualizations();

const setup = (
  message: Partial<MetabotMessage>,
  props?: Partial<ComponentProps<typeof AgentMessage>>,
) =>
  renderWithProviders(
    <AgentMessage
      debug={false}
      readonly={false}
      conversationId="convo-1"
      metabotName="Metabot"
      size="md"
      setFeedbackMessage={() => {}}
      submittedFeedback={undefined}
      message={{
        id: "m1",
        externalId: "msg-1",
        role: "agent",
        parts: [],
        status: { type: "done" },
        ...message,
      }}
      {...props}
    />,
    {
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: true }),
      },
    },
  );

describe("AgentMessage", () => {
  it("hides the action bar on the last agent message while processing", () => {
    renderWithProviders(
      <Messages
        size="md"
        messages={[
          createMockMetabotTextMessage("user", "hi"),
          createMockMetabotTextMessage("agent", "hello"),
        ]}
        isDoingScience
        debug={false}
        conversationId="convo-1"
      />,
    );

    const [, agentMessage] = screen.getAllByTestId("metabot-chat-message");
    expect(
      within(agentMessage).queryByTestId("metabot-chat-message-copy"),
    ).not.toBeInTheDocument();
  });

  it("hides the copy action when the agent response has no text", () => {
    renderWithProviders(
      <Messages
        size="md"
        messages={[
          createMockMetabotTextMessage("user", "hi"),
          createMockMetabotMessage({
            parts: [
              {
                id: "a1",
                role: "agent",
                type: "data_part",
                part: { type: "data-todo_list", data: [] },
              },
            ],
          }),
        ]}
        isDoingScience={false}
        debug={false}
        conversationId="convo-1"
      />,
    );

    const [, agentMessage] = screen.getAllByTestId("metabot-chat-message");
    expect(
      within(agentMessage).queryByTestId("metabot-chat-message-copy"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for a done reply with no visible parts", () => {
    setup({ parts: [createMockMetabotToolCallPart()] }, { onFork: jest.fn() });

    expect(
      screen.queryByTestId("metabot-chat-message"),
    ).not.toBeInTheDocument();
  });

  it("renders extra actions on a tool-only reply in debug mode", () => {
    setup(
      { parts: [createMockMetabotToolCallPart()] },
      { debug: true, extraActions: <span data-testid="picker" /> },
    );

    expect(screen.getByTestId("picker")).toBeInTheDocument();
  });

  it("does not render extra actions on a tool-only reply outside debug mode", () => {
    setup(
      { parts: [createMockMetabotToolCallPart()] },
      { debug: false, extraActions: <span data-testid="picker" /> },
    );

    expect(screen.queryByTestId("picker")).not.toBeInTheDocument();
  });

  describe("reply duration", () => {
    const text = () => createMockMetabotTextPart({ message: "the answer" });
    const toolBlock = () =>
      createMockMetabotChainOfThoughtPart({
        steps: [
          { kind: "tool", id: "t1", name: "analyze_data", status: "ended" },
        ],
      });
    const queryDuration = () => screen.queryByTestId("metabot-reply-duration");

    it("shows how long the server worked on a finished reply", () => {
      setup({ parts: [text()], elapsedMs: 21000 });

      expect(queryDuration()).toHaveTextContent("Worked for 21 seconds");
    });

    it("shows minutes and seconds for a long reply", () => {
      setup({ parts: [text()], elapsedMs: 696000 });

      expect(queryDuration()).toHaveTextContent(
        "Worked for 11 minutes 36 seconds",
      );
    });

    it("drops the seconds on an even minute", () => {
      setup({ parts: [text()], elapsedMs: 60000 });

      expect(queryDuration()).toHaveTextContent("Worked for 1 minute");
    });

    it("rolls a reply under 5 seconds up to Worked briefly", () => {
      setup({ parts: [text()], elapsedMs: 3400 });

      expect(queryDuration()).toHaveTextContent("Worked briefly");
    });

    it("shows one duration for a reply with several chain of thought blocks", () => {
      setup({
        parts: [toolBlock(), text(), toolBlock(), text()],
        elapsedMs: 21000,
      });

      expect(screen.getAllByTestId("metabot-chain-of-thought")).toHaveLength(2);
      expect(screen.getAllByText("Worked on it")).toHaveLength(2);
      expect(screen.getAllByTestId("metabot-reply-duration")).toHaveLength(1);
    });

    it("shows the duration of a reply that errored after it showed work", () => {
      setup({
        parts: [toolBlock()],
        status: { type: "errored", error: { message: "boom" } },
        elapsedMs: 9000,
      });

      expect(queryDuration()).toHaveTextContent("Worked for 9 seconds");
    });

    it("shows the duration after the steps of a reply that errored after text and steps", () => {
      setup({
        parts: [text(), toolBlock()],
        status: { type: "errored", error: { message: "boom" } },
        elapsedMs: 9000,
      });

      const steps = screen.getByTestId("metabot-chain-of-thought");
      const duration = screen.getByTestId("metabot-reply-duration");
      expect(duration).toHaveTextContent("Worked for 9 seconds");
      expect(
        steps.compareDocumentPosition(duration) &
          Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();
    });

    it("keeps the duration under the text of a reply that errored after text and only hidden steps", () => {
      setup({
        parts: [
          text(),
          createMockMetabotChainOfThoughtPart({
            steps: [
              { kind: "tool", id: "t1", name: "load_skill", status: "ended" },
            ],
          }),
        ],
        status: { type: "errored", error: { message: "boom" } },
        elapsedMs: 9000,
      });

      const [textMessage] = screen.getAllByTestId("metabot-chat-message");
      expect(
        within(textMessage).getByTestId("metabot-reply-duration"),
      ).toHaveTextContent("Worked for 9 seconds");
    });

    it("shows no duration on a reply that errored before it showed anything", () => {
      setup({
        status: { type: "errored", error: { message: "boom" } },
        elapsedMs: 300,
      });

      expect(screen.getByTestId("metabot-chat-message")).toBeInTheDocument();
      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("shows no duration on a reply that errored after only hidden steps", () => {
      setup({
        parts: [
          createMockMetabotChainOfThoughtPart({
            steps: [
              { kind: "tool", id: "t1", name: "load_skill", status: "ended" },
            ],
          }),
        ],
        status: { type: "errored", error: { message: "boom" } },
        elapsedMs: 9000,
      });

      expect(screen.getByText(/Something went wrong/)).toBeInTheDocument();
      expect(
        screen.queryByTestId("metabot-chain-of-thought"),
      ).not.toBeInTheDocument();
      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("shows no duration when the server sent none", () => {
      setup({ parts: [text()] });

      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("shows no duration while the reply is streaming", () => {
      setup({ parts: [text()], elapsedMs: 21000 }, { isStreaming: true });

      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("shows no duration on a stopped reply", () => {
      setup({
        parts: [text()],
        status: { type: "aborted" },
        elapsedMs: 21000,
      });

      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("shows no duration in a read-only conversation", () => {
      setup({ parts: [text()], elapsedMs: 21000 }, { readonly: true });

      expect(queryDuration()).not.toBeInTheDocument();
    });

    it("renders nothing for a done reply with no visible parts", () => {
      setup({ parts: [createMockMetabotToolCallPart()], elapsedMs: 21000 });

      expect(
        screen.queryByTestId("metabot-chat-message"),
      ).not.toBeInTheDocument();
    });
  });

  describe("feedback controls", () => {
    const conversation = [
      createMockMetabotTextMessage("user", "hi"),
      createMockMetabotTextMessage("agent", "hello", { externalId: "a1-ext" }),
    ];

    it("shows feedback ratings in an interactive conversation", async () => {
      renderWithProviders(
        <Messages
          size="md"
          messages={conversation}
          isDoingScience={false}
          debug={false}
          conversationId="convo-1"
        />,
      );

      const [, agentMessage] = screen.getAllByTestId("metabot-chat-message");
      expect(await thumbsUp(agentMessage)).toBeInTheDocument();
      expect(await thumbsDown(agentMessage)).toBeInTheDocument();
    });

    it("hides feedback ratings in a read-only conversation", () => {
      renderWithProviders(
        <Messages
          size="md"
          messages={conversation}
          isDoingScience={false}
          debug={false}
          readonly
          conversationId="convo-1"
        />,
      );

      expect(
        screen.queryByTestId("metabot-chat-message-thumbs-up"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByTestId("metabot-chat-message-thumbs-down"),
      ).not.toBeInTheDocument();
    });
  });

  describe("generated chart", () => {
    const generatedChartPart: MetabotMessage["parts"][number] = {
      id: "g1",
      role: "agent",
      type: "data_part",
      part: {
        type: "data-generated_entity",
        data: {
          type: "card",
          id: "chart-1",
          title: "Orders by month",
          query: {
            id: "query-1",
            query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
          },
        },
      },
    };

    it("shows a link to open the chart when charts show as links", () => {
      setup({ parts: [generatedChartPart] }, { chartsAsLinks: true });

      expect(
        screen.getByTestId("metabot-inline-chart-link"),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("metabot-inline-chart"),
      ).not.toBeInTheDocument();
    });
  });

  describe("entity_saved", () => {
    it("renders a 'Chart X saved to Y' block with the container's current name", async () => {
      setupCollectionByIdEndpoint({
        collections: [
          createMockCollection({ id: 5, name: "Personal Collection" }),
        ],
      });
      setupCardEndpoints(createMockCard({ id: 99, name: "Accounts by Day" }));
      setup({
        parts: [
          {
            id: "s1",
            role: "agent",
            type: "data_part",
            part: {
              type: "data-entity_saved",
              data: {
                chart_id: "chart-1",
                card_id: 99,
                destination: { type: "collection", id: 5 },
              },
            },
          },
        ],
      });

      expect(
        await screen.findByText("Personal Collection"),
      ).toBeInTheDocument();
      expect(await screen.findByText("Accounts by Day")).toBeInTheDocument();
    });

    it("renders a plain 'saved' row when the container can't be loaded", async () => {
      fetchMock.get("path:/api/collection/5", { status: 404 });
      setupCardEndpoints(createMockCard({ id: 99, name: "Accounts by Day" }));
      setup({
        parts: [
          {
            id: "s1",
            role: "agent",
            type: "data_part",
            part: {
              type: "data-entity_saved",
              data: {
                chart_id: "chart-1",
                card_id: 99,
                destination: { type: "collection", id: 5 },
              },
            },
          },
        ],
      });

      expect(await screen.findByText("Accounts by Day")).toBeInTheDocument();
      expect(screen.getByText(/saved/)).toBeInTheDocument();
      expect(screen.queryByText(/saved to/)).not.toBeInTheDocument();
    });

    it("resolves a document destination's current name", async () => {
      setupDocumentEndpoints(createMockDocument({ id: 7, name: "Q3 report" }));
      setupCardEndpoints(createMockCard({ id: 99, name: "Accounts by Day" }));
      setup({
        parts: [
          {
            id: "s1",
            role: "agent",
            type: "data_part",
            part: {
              type: "data-entity_saved",
              data: {
                chart_id: "chart-1",
                card_id: 99,
                destination: { type: "document", id: 7 },
              },
            },
          },
        ],
      });

      expect(await screen.findByText("Q3 report")).toBeInTheDocument();
      expect(await screen.findByText("Accounts by Day")).toBeInTheDocument();
    });
  });

  describe("errored status", () => {
    it("shows locked message for metabase_ai_managed_locked errors", () => {
      setup({
        status: {
          type: "errored",
          error: { type: "metabase_ai_managed_locked" },
          display: {
            type: "locked",
            message: "You've used all of your included AI service tokens.",
          },
        },
      });

      expect(
        screen.getByText(
          /You've used all of your included AI service tokens\./,
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("link", { name: /Start paid subscription/ }),
      ).toHaveAttribute(
        "href",
        "https://store.staging.metabase.com/account/manage/plans",
      );
    });

    it("shows the custom display message when provided", () => {
      setup({
        status: {
          type: "errored",
          error: { type: "stream_error" },
          display: {
            type: "alert",
            message: "The model is overloaded, please try again.",
          },
        },
      });

      expect(
        screen.getByText(/The model is overloaded, please try again\./),
      ).toBeInTheDocument();
    });

    it("shows generic alert message when display message is missing", () => {
      setup({ status: { type: "errored", error: { type: "stream_error" } } });

      expect(screen.getByText(/Something went wrong/)).toBeInTheDocument();
    });

    it("shows a refresh button for conversation_out_of_sync errors that reloads the conversation", async () => {
      const { store } = renderMetabotChat();
      fetchMock.post(`path:/api/metabot/agent-streaming`, 409);

      await enterChatMessage("How many orders?");

      await assertConversation([
        ["user", "How many orders?"],
        ["agent", METABOT_ERR_MSG.outOfSync],
      ]);
      expect(await input()).toHaveTextContent("How many orders?");

      const conversationId = conversationIdForAgent(store);
      const reloaded: ["user" | "agent", string][] = [
        ["user", "How many orders?"],
        ["agent", "There are 42 orders."],
        ["user", "And grouped by month?"],
        ["agent", "Here is the monthly breakdown."],
      ];
      setupGetMetabotConversationEndpoint(
        createMockMetabotConversationDetail({
          conversation_id: conversationId,
          messages: reloaded.map(([role, message]) =>
            createMockMetabotTextMessage(role, message),
          ),
        }),
      );

      await userEvent.click(
        await screen.findByTestId("metabot-chat-message-refresh"),
      );

      await assertConversation(reloaded);
      expect(await input()).toHaveTextContent("");
    });

    it("renders the raw error payload as a debug card when debug is true", () => {
      setup(
        {
          status: {
            type: "errored",
            error: { type: "stream_error", message: "boom" },
          },
        },
        { debug: true },
      );

      const debugCard = screen.getByTestId(
        "metabot-chat-message-turn-alert-debug",
      );
      expect(debugCard).toHaveTextContent(/stream_error/);
      expect(debugCard).toHaveTextContent(/boom/);
    });
  });

  describe("incomplete status", () => {
    const incompleteStatus = (
      finishReason: MetabotIncompleteFinishReason,
    ): MetabotMessageStatus => ({ type: "incomplete", finishReason });

    it("offers to continue a length-limited response", async () => {
      const onContinue = jest.fn();
      setup({ status: incompleteStatus("length") }, { onContinue });

      expect(
        screen.getByText(/was cut off because it hit the maximum length/),
      ).toBeInTheDocument();
      await userEvent.click(await continueResponseButton());
      expect(onContinue).toHaveBeenCalled();
    });

    it("offers to continue a step-limited response", async () => {
      const onContinue = jest.fn();
      setup({ status: incompleteStatus("tool-calls") }, { onContinue });

      expect(
        screen.getByText(/paused after reaching its step limit/),
      ).toBeInTheDocument();
      await userEvent.click(await continueResponseButton());
      expect(onContinue).toHaveBeenCalled();
    });

    it("shows a terminal notice when the context window is full", () => {
      setup({
        status: {
          type: "incomplete",
          finishReason: "length",
          contextWindowFull: true,
        },
      });

      expect(
        screen.getByText(/reached its maximum length and can't continue/),
      ).toBeInTheDocument();
    });

    it("explains a content-filtered response", () => {
      setup({ status: incompleteStatus("content-filter") });

      expect(
        screen.getByText(/was stopped by a content filter/),
      ).toBeInTheDocument();
    });

    it("hides the continue button without a handler", () => {
      setup({ status: incompleteStatus("tool-calls") });

      expect(queryContinueResponseButton()).not.toBeInTheDocument();
    });

    it("falls back to a generic notice for other reasons", () => {
      setup({ status: incompleteStatus("other") });

      expect(
        screen.getByText(/stopped before it finished/),
      ).toBeInTheDocument();
    });
  });
});

describe("UserMessage chart mentions", () => {
  it("renders a chart mention as an icon chip using conversation state", async () => {
    const datasetQuery = Lib.createTestJsQuery(
      SAMPLE_PROVIDER,
      DEFAULT_TEST_QUERY,
    );
    const initialState = getMetabotInitialState();
    const omnibotConversationId = checkNotNull(
      initialState.agents.omnibot,
    ).conversationId;
    const metabotState = updateTestConversation(
      initialState,
      omnibotConversationId,
      {
        state: {
          charts: {
            "chart-1": {
              queries: [datasetQuery],
              visualization_settings: { chart_type: "bar" },
            },
          },
        },
      },
    );

    renderWithProviders(
      <Messages
        size="md"
        messages={[
          createMockMetabotTextMessage(
            "user",
            "[Revenue by Product Category](metabase://chart/chart-1) test",
          ),
        ]}
        isDoingScience={false}
        debug={false}
        conversationId="convo-1"
      />,
      {
        storeInitialState: createMockState({
          metabot: metabotState,
          currentUser: createMockUser(),
        }),
      },
    );

    expect(
      await screen.findByText("Revenue by Product Category"),
    ).toBeInTheDocument();
    expect(screen.getByRole("img", { name: "bar icon" })).toBeInTheDocument();
  });
});
