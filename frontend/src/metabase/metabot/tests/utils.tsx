import type { ThunkDispatch, UnknownAction } from "@reduxjs/toolkit";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupDatabaseListEndpoint,
  setupGetMetabotConversationTitleEndpoint,
  setupListMetabotConversationsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  type RenderWithProvidersOptions,
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type { SSEEvent } from "metabase/api/ai-streaming/sse-types";
import {
  type MockStreamedEndpointParams,
  createMockReadableStream,
  createMockSSEStream,
  createPauses,
  mockStreamedEndpoint,
} from "metabase/api/ai-streaming/test-utils";
import type { State } from "metabase/redux/store";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import type {
  MetabotConversation,
  MetabotInfo,
  User,
} from "metabase-types/api";
import {
  createMockMetabotInfo,
  createMockUser,
  createMockUserMetabotPermissions,
} from "metabase-types/api/mocks";

import { Metabot } from "../components/Metabot";
import "../components/MetabotChat/MetabotChat";
import { FIXED_METABOT_ENTITY_IDS } from "../constants";
import { MetabotProvider, useMetabotPrompt } from "../context";
import {
  type MetabotAgentId,
  type MetabotConversationState,
  type MetabotState,
  fixedMetabotAgentIds,
  getMetabotState,
  metabotReducer,
  setVisible,
} from "../state";
import { sendAgentRequest } from "../state/actions";
import {
  createAgentState,
  createConversationForAgent,
  getMetabotInitialState,
} from "../state/reducer-utils";

export { createMockReadableStream, createMockSSEStream, createPauses };

type MetabotStoreLike = { getState: () => { metabot: unknown } };

const agentIn = (state: MetabotState, agentId: MetabotAgentId) =>
  checkNotNull(state.agents[agentId]);

const convoIn = (state: MetabotState, conversationId: string) =>
  checkNotNull(state.conversations[conversationId]);

/** Returns a copy of `state` with `overrides` applied to an existing conversation. */
export const updateTestConversation = (
  state: MetabotState,
  conversationId: string,
  overrides: Partial<MetabotConversationState>,
): MetabotState => ({
  ...state,
  conversations: {
    ...state.conversations,
    [conversationId]: { ...convoIn(state, conversationId), ...overrides },
  },
});

export const conversationIdForAgent = (
  store: MetabotStoreLike,
  agentId: MetabotAgentId = "omnibot",
) => agentIn(getMetabotState(store.getState()), agentId).conversationId;

export const convoForAgent = (
  store: MetabotStoreLike,
  agentId: MetabotAgentId = "omnibot",
) =>
  convoIn(
    getMetabotState(store.getState()),
    conversationIdForAgent(store, agentId),
  );

// starts turns without making an API request
export const startRequestlessAgentTurn = (
  store: { dispatch: (action: unknown) => unknown },
  conversationId: string,
  assistantMessageId?: string,
) =>
  store.dispatch({
    type: sendAgentRequest.pending.type,
    meta: {
      arg: {
        conversation_id: conversationId,
        assistant_message_id: assistantMessageId,
      },
    },
  });

// make ids easer to address than production's random uuids
export const testConversationId = (agentId: MetabotAgentId) =>
  `convo-${agentId}`;

export const createTestMetabotState = ({
  visibleAgentIds = [],
  conversationTitle,
}: {
  visibleAgentIds?: MetabotAgentId[];
  conversationTitle?: string;
} = {}): MetabotState => {
  const agentConversations = fixedMetabotAgentIds.map((agentId) => ({
    agentId,
    conversationId: testConversationId(agentId),
  }));

  return {
    ...getMetabotInitialState(),
    conversations: Object.fromEntries(
      agentConversations.map(({ agentId, conversationId }) => [
        conversationId,
        createConversationForAgent(agentId, {
          conversationId,
          title: conversationTitle,
        }),
      ]),
    ),
    agents: Object.fromEntries(
      agentConversations.map(({ agentId, conversationId }) => [
        agentId,
        createAgentState(conversationId, {
          visible: visibleAgentIds.includes(agentId),
        }),
      ]),
    ),
  };
};

const mockReducedMotion = () => {
  window.matchMedia = (query: string) =>
    // jsdom has no matchMedia; this stub only needs the fields our code reads.
    ({
      matches: query.includes("prefers-reduced-motion"),
      media: query,
      onchange: null,
      addEventListener: () => {},
      removeEventListener: () => {},
      addListener: () => {},
      removeListener: () => {},
      dispatchEvent: () => false,
    }) as unknown as MediaQueryList;
};

/** Shows the draft of one agent, and a button that sets it to "<label> draft". */
export function DraftProbe({
  agentId,
  label,
}: {
  agentId: MetabotAgentId;
  label: string;
}) {
  const { prompt, setPrompt } = useMetabotPrompt(agentId);
  return (
    <>
      <output data-testid={`${label}-draft`}>{prompt}</output>
      <button
        onClick={() => setPrompt(`${label} draft`)}
      >{`Type in ${label}`}</button>
    </>
  );
}

export const mockAgentEndpoint = (params: MockStreamedEndpointParams) =>
  mockStreamedEndpoint("/api/metabot/agent-streaming", params);

export const chat = () => screen.findByTestId("metabot-chat");
export const conversationTitle = () =>
  screen.findByTestId("metabot-conversation-title");
export const queryConversationTitle = () =>
  screen.queryByTestId("metabot-conversation-title");
export const chatMessages = async ({
  includeChainOfThought = false,
}: { includeChainOfThought?: boolean } = {}) => {
  const messages = await screen.findAllByTestId("metabot-chat-message");
  return includeChainOfThought
    ? messages
    : messages.filter(
        (el) => !within(el).queryByTestId("metabot-chain-of-thought"),
      );
};
export const lastChatMessage = async (options?: {
  includeChainOfThought?: boolean;
}) => (await chatMessages(options)).at(-1);
export const input = async () => {
  const chatInput = await screen.findByTestId("metabot-chat-input");
  return chatInput.querySelector<HTMLElement>("[contenteditable]")!;
};
export const enterChatMessage = async (message: string, send = true) => {
  // using userEvent.type works locally but in CI characters are sometimes dropped
  // so "Who is your favorite?" becomes something like "Woi or fvrite?"
  const editor = await input();
  editor.textContent = message;
  fireEvent.input(editor, {
    target: { textContent: message },
  });
  if (send) {
    await userEvent.type(await input(), "{Enter}");
  }
  // The editor picks up these DOM changes through a MutationObserver, which
  // React cannot see as part of this call, so flush the state it sets.
  await waitFor(() => {});
};
export const sendMessageButton = () =>
  screen.findByTestId("metabot-send-message");
export const stopResponseButton = () =>
  screen.findByTestId("metabot-stop-response");
export const continueResponseButton = () =>
  screen.findByTestId("metabot-chat-message-continue");
export const queryContinueResponseButton = () =>
  screen.queryByTestId("metabot-chat-message-continue");
export const queryTurnAlert = () =>
  screen.queryByTestId("metabot-chat-message-turn-alert");
export const closeChatButton = () => screen.findByTestId("metabot-close-chat");
export const responseLoader = () =>
  screen.findByTestId("metabot-response-loader");
export const newConversationButton = () =>
  screen.findByTestId("metabot-new-conversation");

// Feedback helpers
export const feedbackModal = () =>
  screen.findByTestId("metabot-feedback-modal");
export const thumbsUp = (message: HTMLElement) =>
  within(message).findByTestId("metabot-chat-message-thumbs-up");
export const thumbsDown = (message: HTMLElement) =>
  within(message).findByTestId("metabot-chat-message-thumbs-down");
export const mockFeedbackEndpoint = () => {
  const path = "path:/api/metabot/feedback";
  fetchMock.post(path, 204);
  return {
    calls: () => fetchMock.callHistory.calls(path),
  };
};

// Fork helpers
export const forkButton = (message: HTMLElement) =>
  within(message).findByTestId("metabot-chat-message-fork");
export const mockForkEndpoint = (
  response: Record<string, unknown> = {},
  status = 200,
) => {
  fetchMock.post(
    "express:/api/metabot/conversations/:id/fork",
    status === 200 ? { status, body: response } : status,
    { name: "metabot-fork" },
  );
  return {
    calls: (matcher?: Parameters<typeof fetchMock.callHistory.calls>[1]) =>
      fetchMock.callHistory.calls("metabot-fork", matcher),
  };
};

export const assertVisible = async () =>
  expect(await screen.findByTestId("metabot-chat")).toBeInTheDocument();
export const assertNotVisible = async () =>
  await waitFor(() => {
    expect(screen.queryByTestId("metabot-chat")).not.toBeInTheDocument();
  });

export const hideMetabot = (
  dispatch: any,
  agentId: MetabotAgentId = "omnibot",
) => act(() => dispatch(setVisible({ agentId, visible: false })));
export const showMetabot = (
  dispatch: any,
  agentId: MetabotAgentId = "omnibot",
) => act(() => dispatch(setVisible({ agentId, visible: true })));

export const assertConversation = async (
  expectedMessages: ["user" | "agent", string | RegExp][],
) => {
  if (!expectedMessages.length) {
    await waitFor(() => {
      expect(
        screen.queryByTestId("metabot-chat-message"),
      ).not.toBeInTheDocument();
    });
    return;
  }

  await waitFor(async () => {
    const realMessages = await chatMessages();
    expect(realMessages.length).toBe(expectedMessages.length);
    expectedMessages.forEach(([expectedRole, expectedMessage], index) => {
      const realMessage = realMessages[index];
      expect(realMessage).toHaveAttribute("data-message-role", expectedRole);
      expect(realMessage).toHaveTextContent(expectedMessage);
    });
  });
};

export const expectContextUsage = (percent: number) =>
  waitFor(() =>
    expect(screen.getByTestId("metabot-context-usage-ring")).toHaveAttribute(
      "aria-label",
      `${percent}% of the context window used`,
    ),
  );

export const lastReqBody = async (
  agentSpy: ReturnType<typeof mockAgentEndpoint>,
) => {
  await waitFor(() => expect(agentSpy).toHaveBeenCalled());
  // The client calls `fetch(new Request(url, init))`, so the body lives on the
  // Request object rather than a separate init arg.
  const [request] =
    agentSpy.mock.calls.findLast(
      ([req]) =>
        req instanceof Request &&
        req.url.includes("/api/metabot/agent-streaming"),
    ) ?? [];
  // Unjustified type cast. FIXME
  return JSON.parse(await (request as Request).clone().text());
};

// Common mock response fixtures
export const whoIsYourFavoriteResponse: SSEEvent[] = [
  { type: "start", messageId: "msg_test_favorite" },
  { type: "text-start", id: "t1" },
  { type: "text-delta", id: "t1", delta: "You, but don't tell anyone." },
  { type: "text-end", id: "t1" },
  { type: "data-state", data: { queries: {} } },
];

export const incompleteResponse = (
  finishReason: "length" | "tool-calls",
  messageMetadata?: { contextTokens: number; contextWindowTokens: number },
): SSEEvent[] => [
  { type: "start", messageId: "msg_incomplete" },
  { type: "text-start", id: "t1" },
  { type: "text-delta", id: "t1", delta: "Here is the start of a long answer" },
  { type: "text-end", id: "t1" },
  { type: "finish", finishReason, messageMetadata },
];

export const erroredResponse: SSEEvent[] = [
  { type: "error", errorText: "Anthropic API key expired or invalid" },
];

export const startedThenErroredResponse: SSEEvent[] = [
  { type: "start", messageId: "msg_errored" },
  { type: "error", errorText: "Anthropic API key expired or invalid" },
];

// Admin-configured quota exceeded — the error code rides on the trailing
// `finish` event's messageMetadata
export const adminQuotaLimitErroredResponse: SSEEvent[] = [
  {
    type: "error",
    errorText:
      "You have reached your AI usage limit for the current period. Please contact your administrator.",
  },
  {
    type: "finish",
    finishReason: "error",
    messageMetadata: { errorCode: "ai_usage_limit_reached" },
  },
];

export const TEST_METABOT_IDS = { INTERNAL: 41, EMBEDDED: 42 } as const;

type DefaultMetabotOverrides = {
  default?: Partial<MetabotInfo>;
  embedded?: Partial<MetabotInfo>;
};

export function buildDefaultMetabots(
  overrides: DefaultMetabotOverrides = {},
): MetabotInfo[] {
  return [
    createMockMetabotInfo({
      id: TEST_METABOT_IDS.INTERNAL,
      entity_id: FIXED_METABOT_ENTITY_IDS.DEFAULT,
      ...overrides.default,
    }),
    createMockMetabotInfo({
      id: TEST_METABOT_IDS.EMBEDDED,
      entity_id: FIXED_METABOT_ENTITY_IDS.EMBEDDED,
      name: "Embedded Metabot",
      ...overrides.embedded,
    }),
  ];
}

// Setup function for metabot tests
export function setup(
  options: {
    ui?: React.ReactElement;
    metabotInitialState?: MetabotState;
    currentUser?: User | null | undefined;
    promptSuggestions?: { prompt: string }[];
    storeInitialState?: RenderWithProvidersOptions["storeInitialState"];
    customReducers?: RenderWithProvidersOptions["customReducers"];
    isConfigured?: boolean;
    conversations?: MetabotConversation[];
    conversationTitle?: string | null;
    withRouter?: boolean;
    initialRoute?: string;
  } | void,
) {
  mockReducedMotion(); // induce reduced motion to avoid waiting for streaming to finish

  const settings = mockSettings({
    "llm-metabot-configured?": options?.isConfigured ?? true,
  });

  setupEnterprisePlugins();

  const {
    ui = <Metabot />,
    currentUser = createMockUser(),
    metabotInitialState,
    promptSuggestions = [],
    storeInitialState = {},
    customReducers,
    conversations = [],
    conversationTitle = "Test Conversation Title",
    withRouter = false,
    initialRoute,
  } = options || {};

  const metabotState =
    metabotInitialState ??
    createTestMetabotState({
      visibleAgentIds: ["omnibot"],
      conversationTitle: conversationTitle || undefined,
    });

  fetchMock.get(
    `path:/api/metabot/metabot/${FIXED_METABOT_ENTITY_IDS.DEFAULT}/prompt-suggestions`,
    { prompts: promptSuggestions, offset: 0, limit: 3, total: 3 },
  );
  fetchMock.get(
    "path:/api/metabot/permissions/user-permissions",
    createMockUserMetabotPermissions(),
  );
  setupDatabaseListEndpoint([]);
  setupListMetabotConversationsEndpoint(conversations);
  setupGetMetabotConversationTitleEndpoint(
    conversationTitle
      ? { status: "ready", title: conversationTitle }
      : { status: "pending", title: null },
  );

  const content =
    withRouter && initialRoute ? (
      <Route
        path={initialRoute}
        element={<MetabotProvider>{ui}</MetabotProvider>}
      />
    ) : (
      <MetabotProvider>{ui}</MetabotProvider>
    );

  const { store, rerender, router } = renderWithProviders(content, {
    storeInitialState: createMockState({
      ...storeInitialState,
      settings: {
        ...settings,
        ...(storeInitialState.settings ?? {}),
      },
      currentUser: currentUser ? currentUser : undefined,
      metabot: metabotState,
    }),
    customReducers: {
      ...customReducers,
      metabot: metabotReducer,
    },
    withRouter,
    withUndos: true,
    ...(initialRoute ? { initialRoute } : {}),
  });

  return {
    rerender,
    router,
    conversationIds: Object.keys(metabotState.conversations),
    // Unjustified type cast. FIXME
    store: store as Omit<typeof store, "getState" | "dispatch"> & {
      getState: () => State;
      dispatch: ThunkDispatch<State, unknown, UnknownAction>;
    },
  };
}
