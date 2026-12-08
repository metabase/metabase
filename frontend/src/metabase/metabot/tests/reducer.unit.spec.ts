import { configureStore } from "@reduxjs/toolkit";
import { createDraft } from "immer";

import { createMockMetabotMessage } from "__support__/server-mocks";
import {
  type MetabotState,
  metabotActions,
  metabotReducer,
} from "metabase/metabot/state";
import { LOCATION_CHANGE } from "metabase/router";

import { METABOT_PROFILE_OVERRIDES } from "../constants";
import { sendAgentRequest } from "../state/actions";
import {
  createConversation,
  getMetabotInitialState,
  getRequestConversation,
} from "../state/reducer-utils";

import {
  conversationIdForAgent,
  convoForAgent,
  createTestMetabotState,
  startRequestlessAgentTurn,
  testConversationId,
} from "./utils";

const createTestStore = (initialState?: Partial<MetabotState>) =>
  configureStore({
    reducer: {
      metabot: metabotReducer,
    },
    preloadedState: {
      metabot: { ...createTestMetabotState(), ...initialState },
    },
  });

const requestAction = (arg: Partial<{ conversation_id: string }> = {}) => ({
  meta: { arg: { conversation_id: "matching-id", ...arg } },
});

// tool-call and chain-of-thought events only ever arrive inside a message the
// stream has already opened
const createStreamingStore = () => {
  const store = createTestStore();
  startRequestlessAgentTurn(store, testConversationId("omnibot"));
  return store;
};

describe("metabot reducer", () => {
  describe("agents and conversations", () => {
    it("seeds each agent with its own conversation record", () => {
      const state = getMetabotInitialState();
      const conversationIds = Object.values(state.agents).map(
        (agent) => agent?.conversationId,
      );

      expect(new Set(conversationIds).size).toBe(conversationIds.length);
      conversationIds.forEach((id) =>
        expect(state.conversations[id!]).toBeDefined(),
      );
    });

    it("re-applies the agent's profile default when it opens a new conversation", () => {
      const store = createTestStore();
      store.dispatch(metabotActions.startNewConversation({ agentId: "sql" }));

      expect(convoForAgent(store, "sql").profileOverride).toBe(
        METABOT_PROFILE_OVERRIDES.SQL,
      );
    });

    it("applies the agent's profile default to a conversation it attaches to", () => {
      const store = createTestStore();
      store.dispatch(
        metabotActions.attachAgentToConversation({
          agentId: "ask",
          conversationId: "convo-from-url",
        }),
      );

      expect(convoForAgent(store, "ask")).toMatchObject({
        conversationId: "convo-from-url",
        profileOverride: METABOT_PROFILE_OVERRIDES.NLQ,
      });
    });

    it("evicts a conversation an agent walked away from without using", () => {
      const store = createTestStore();
      const abandoned = conversationIdForAgent(store, "omnibot");

      store.dispatch(
        metabotActions.startNewConversation({ agentId: "omnibot" }),
      );

      expect(store.getState().metabot.conversations[abandoned]).toBeUndefined();
    });

    it("keeps a conversation another agent still points at", () => {
      const store = createTestStore();
      const shared = conversationIdForAgent(store, "omnibot");
      store.dispatch(
        metabotActions.attachAgentToConversation({
          agentId: "sql",
          conversationId: shared,
        }),
      );

      store.dispatch(
        metabotActions.startNewConversation({ agentId: "omnibot" }),
      );

      expect(store.getState().metabot.conversations[shared]).toBeDefined();
    });

    it("does not keep a conversation when a snapshot arrives after every agent has moved on", () => {
      const store = createTestStore();
      store.dispatch(
        metabotActions.attachAgentToConversation({
          agentId: "ask",
          conversationId: "convo-a",
        }),
      );
      store.dispatch(
        metabotActions.attachAgentToConversation({
          agentId: "ask",
          conversationId: "convo-b",
        }),
      );

      // the fetch kicked off by loadConversation("convo-a") lands after the
      // agent already walked away, e.g. two rapid history selections
      store.dispatch(
        metabotActions.setConversationSnapshot({
          conversationId: "convo-a",
          messages: [],
        }),
      );

      expect(store.getState().metabot.conversations["convo-a"]).toBeUndefined();
    });

    it("keeps an abandoned conversation that was written to this session", () => {
      const store = createTestStore();
      const abandoned = conversationIdForAgent(store, "omnibot");
      store.dispatch(
        metabotActions.addUserMessage({
          conversationId: abandoned,
          id: "u1",
          type: "text",
          message: "hi",
        }),
      );

      store.dispatch(
        metabotActions.startNewConversation({ agentId: "omnibot" }),
      );

      expect(store.getState().metabot.conversations[abandoned]).toBeDefined();
    });

    it("rebuilds the display of a server-coded error from a snapshot", () => {
      const store = createTestStore();
      const conversationId = testConversationId("omnibot");
      const error = { type: "ai_provider_context_full", message: "full" };
      store.dispatch(
        metabotActions.setConversationSnapshot({
          conversationId,
          messages: [
            createMockMetabotMessage({
              role: "agent",
              status: { type: "errored", error },
            }),
          ],
        }),
      );

      expect(convoForAgent(store, "omnibot").messages[0].status).toEqual({
        type: "errored",
        error,
        display: { type: "message", message: "full" },
      });
    });
  });

  describe("location changes", () => {
    const locationChange = (pathname: string) => ({
      type: LOCATION_CHANGE,
      payload: { pathname, search: "", hash: "", state: undefined, key: "t" },
    });

    it("attaches the ask agent to the conversation in the URL", () => {
      const store = createTestStore();
      store.dispatch(locationChange("/metabot/conversation/convo-from-url"));

      expect(conversationIdForAgent(store, "ask")).toBe("convo-from-url");
      expect(
        store.getState().metabot.conversations["convo-from-url"],
      ).toBeDefined();
    });

    it("starts a fresh ask conversation on each navigation to the ask page", () => {
      const store = createTestStore();
      const seeded = conversationIdForAgent(store, "ask");

      store.dispatch(locationChange("/question/ask"));
      const first = conversationIdForAgent(store, "ask");
      expect(first).not.toBe(seeded);

      store.dispatch(locationChange("/question/ask"));
      expect(conversationIdForAgent(store, "ask")).not.toBe(first);
    });

    it("leaves the ask agent alone on unrelated routes", () => {
      const store = createTestStore();
      const seeded = conversationIdForAgent(store, "ask");

      store.dispatch(locationChange("/dashboard/1"));

      expect(conversationIdForAgent(store, "ask")).toBe(seeded);
    });
  });

  describe("getRequestConversation", () => {
    it("should return undefined if no matching convo", () => {
      const state = createDraft(getMetabotInitialState());

      expect(
        getRequestConversation(
          state,
          requestAction({ conversation_id: "some-id" }),
        ),
      ).toBeUndefined();
    });

    it("should return undefined if the conversation's conversation_id doesn't match the value in the store", () => {
      const state = createDraft(getMetabotInitialState());
      state.conversations["stored-id"] = createDraft(
        createConversation({ conversationId: "stored-id" }),
      );
      expect(
        getRequestConversation(
          state,
          requestAction({ conversation_id: "different-id" }),
        ),
      ).toBeUndefined();
    });

    it("should return the conversation the request targets", () => {
      const state = createDraft(getMetabotInitialState());
      const convo = createDraft(
        createConversation({ conversationId: "matching-id" }),
      );
      state.conversations["matching-id"] = convo;
      expect(getRequestConversation(state, requestAction())).toBe(convo);
    });
  });

  it("settles an aborted rejection that carries no payload", () => {
    const conversationId = testConversationId("omnibot");
    const store = createTestStore();
    startRequestlessAgentTurn(store, conversationId);

    store.dispatch({
      type: sendAgentRequest.rejected.type,
      error: { message: "Aborted" },
      meta: {
        aborted: true,
        arg: { conversation_id: conversationId },
      },
    });

    expect(convoForAgent(store, "omnibot").messages.at(-1)?.status).toEqual({
      type: "aborted",
    });
  });

  describe("reply duration", () => {
    const conversationId = testConversationId("omnibot");
    const lastMessage = (store: ReturnType<typeof createTestStore>) =>
      convoForAgent(store, "omnibot").messages.at(-1);
    const settle = (
      store: ReturnType<typeof createTestStore>,
      messageMetadata: { elapsedMs?: number },
    ) =>
      store.dispatch({
        type: sendAgentRequest.fulfilled.type,
        payload: {
          conversation_id: conversationId,
          processedResponse: { messageMetadata },
        },
        meta: { arg: { conversation_id: conversationId } },
      });

    it("stores the server's elapsed time on the reply when the turn finishes", () => {
      const store = createStreamingStore();
      settle(store, { elapsedMs: 21000 });

      expect(lastMessage(store)).toMatchObject({
        status: { type: "done" },
        elapsedMs: 21000,
      });
    });

    it("leaves the reply without a duration when the server sends none", () => {
      const store = createStreamingStore();
      settle(store, {});

      expect(lastMessage(store)?.status).toEqual({ type: "done" });
      expect(lastMessage(store)?.elapsedMs).toBeUndefined();
    });

    it("stores the server's elapsed time on a reply that errored", () => {
      const store = createStreamingStore();
      store.dispatch({
        type: sendAgentRequest.rejected.type,
        payload: {
          type: "error",
          conversation_id: conversationId,
          shouldRetry: true,
          serverStarted: true,
          error: { message: "boom" },
          elapsedMs: 900,
        },
        error: { message: "Rejected" },
        meta: { arg: { conversation_id: conversationId } },
      });

      expect(lastMessage(store)).toMatchObject({
        status: { type: "errored" },
        elapsedMs: 900,
      });
    });

    it("leaves a stopped reply without a duration", () => {
      const store = createStreamingStore();
      store.dispatch({
        type: sendAgentRequest.rejected.type,
        payload: {
          type: "abort",
          conversation_id: conversationId,
          shouldRetry: false,
          unresolved_tool_calls: [],
        },
        error: { message: "Aborted" },
        meta: { aborted: true, arg: { conversation_id: conversationId } },
      });

      expect(lastMessage(store)?.status).toEqual({ type: "aborted" });
      expect(lastMessage(store)?.elapsedMs).toBeUndefined();
    });

    it("keeps the elapsed time of a reply loaded from a snapshot", () => {
      const store = createTestStore();
      store.dispatch(
        metabotActions.setConversationSnapshot({
          conversationId,
          messages: [
            createMockMetabotMessage({ role: "agent", elapsedMs: 42500 }),
          ],
        }),
      );

      expect(lastMessage(store)?.elapsedMs).toBe(42500);
    });
  });

  describe("tool calls", () => {
    const conversationId = testConversationId("omnibot");
    const getToolCallMessages = (store: ReturnType<typeof createTestStore>) =>
      convoForAgent(store, "omnibot")
        .messages.flatMap((t) => t.parts)
        .filter((p) => p.type === "tool_call");

    it("toolCallStart is idempotent for the same toolCallId", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
        }),
      );
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
        }),
      );

      const convo = convoForAgent(store, "omnibot");
      expect(getToolCallMessages(store)).toHaveLength(1);
      expect(convo?.activeToolCalls).toHaveLength(1);
    });

    it("toolCallArgs updates the existing tool-call message when toolCallStart preceded it", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
        }),
      );
      store.dispatch(
        metabotActions.toolCallArgs({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
          args: '{"foo":1}',
        }),
      );

      const convo = convoForAgent(store, "omnibot");
      expect(getToolCallMessages(store)).toEqual([
        expect.objectContaining({
          id: "x",
          type: "tool_call",
          args: '{"foo":1}',
          status: "started",
        }),
      ]);
      expect(convo?.activeToolCalls).toHaveLength(1);
    });

    it("toolCallArgs creates a tool-call message when no tool-input-start preceded it", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallArgs({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
          args: '{"foo":1}',
        }),
      );

      const convo = convoForAgent(store, "omnibot");
      expect(getToolCallMessages(store)).toEqual([
        expect.objectContaining({
          id: "x",
          type: "tool_call",
          args: '{"foo":1}',
          status: "started",
        }),
      ]);
      expect(convo?.activeToolCalls).toHaveLength(1);
    });

    it("toolCallEnd marks the tool-call message as errored", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "x",
          toolName: "analyze_data",
        }),
      );
      store.dispatch(
        metabotActions.toolCallEnd({
          conversationId,
          toolCallId: "x",
          result: "boom",
          isError: true,
        }),
      );

      const convo = convoForAgent(store, "omnibot");
      expect(getToolCallMessages(store)).toEqual([
        expect.objectContaining({
          id: "x",
          type: "tool_call",
          status: "ended",
          result: "boom",
          is_error: true,
        }),
      ]);
      expect(convo?.activeToolCalls).toEqual([
        expect.objectContaining({ id: "x", status: "ended" }),
      ]);
    });
  });

  describe("chain of thought", () => {
    const conversationId = testConversationId("omnibot");
    const getConvo = (store: ReturnType<typeof createTestStore>) =>
      convoForAgent(store, "omnibot");
    const getChain = (store: ReturnType<typeof createTestStore>) =>
      getConvo(store)
        .messages.flatMap((t) => t.parts)
        .find((p) => p.type === "chain_of_thought");

    it("accumulates reasoning deltas into one chain step", () => {
      const store = createStreamingStore();
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      store.dispatch(
        metabotActions.reasoningDelta({ conversationId, text: "Think" }),
      );
      store.dispatch(
        metabotActions.reasoningDelta({ conversationId, text: "ing" }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        { kind: "reasoning", text: "Thinking" },
      ]);
      expect(chain?.finished).toBe(false);
    });

    it("interleaves tool calls between reasoning blocks in order", () => {
      const store = createStreamingStore();
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      store.dispatch(
        metabotActions.reasoningDelta({ conversationId, text: "look" }),
      );
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
        }),
      );
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      store.dispatch(
        metabotActions.reasoningDelta({ conversationId, text: "now" }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        { kind: "reasoning", text: "look" },
        { kind: "tool", id: "t1", name: "search", status: "started" },
        { kind: "reasoning", text: "now" },
      ]);
    });

    it("marks a tool step ended when its result arrives", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
        }),
      );
      store.dispatch(
        metabotActions.toolCallEnd({
          conversationId,
          toolCallId: "t1",
          result: "ok",
        }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        { kind: "tool", id: "t1", name: "search", status: "ended" },
      ]);
    });

    it("stores the args on a tool step that started before they arrived", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "construct_notebook_query",
        }),
      );
      store.dispatch(
        metabotActions.toolCallArgs({
          conversationId,
          toolCallId: "t1",
          toolName: "construct_notebook_query",
          args: '{"row_limit":5}',
        }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        {
          kind: "tool",
          id: "t1",
          name: "construct_notebook_query",
          status: "started",
          args: '{"row_limit":5}',
        },
      ]);
    });

    it("stores the args on a tool step that the args start", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallArgs({
          conversationId,
          toolCallId: "t1",
          toolName: "construct_notebook_query",
          args: '{"row_limit":5}',
        }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        {
          kind: "tool",
          id: "t1",
          name: "construct_notebook_query",
          status: "started",
          args: '{"row_limit":5}',
        },
      ]);
    });

    it("marks the matching tool step errored when its call fails", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
        }),
      );
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t2",
          toolName: "read_resource",
        }),
      );
      store.dispatch(
        metabotActions.toolCallEnd({
          conversationId,
          toolCallId: "t1",
          result: "Search is unavailable",
          isError: true,
        }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        { kind: "tool", id: "t1", name: "search", status: "errored" },
        { kind: "tool", id: "t2", name: "read_resource", status: "started" },
      ]);
    });

    it("persists the chain but closes it when the answer text starts", () => {
      const store = createStreamingStore();
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      store.dispatch(
        metabotActions.reasoningDelta({ conversationId, text: "hmm" }),
      );
      store.dispatch(
        metabotActions.addAgentTextDelta({
          conversationId,
          text: "hi",
          blockId: "t1",
        }),
      );

      // the chain message stays in history, and its id is released
      expect(getChain(store)).toBeDefined();
      expect(getChain(store)?.finished).toBe(true);

      // later reasoning starts a fresh chain after the answer text
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      const chains = getConvo(store)
        ?.messages.flatMap((t) => t.parts)
        .filter((p) => p.type === "chain_of_thought");
      expect(chains).toHaveLength(2);
    });

    it("attaches search results to their tool step, even after the chain closed", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
        }),
      );
      store.dispatch(
        metabotActions.addAgentTextDelta({
          conversationId,
          text: "hi",
          blockId: "t1",
        }),
      );
      store.dispatch(
        metabotActions.toolCallSearchResults({
          conversationId,
          toolCallId: "t1",
          totalCount: 1,
          results: [{ id: 1, type: "table", name: "orders" }],
        }),
      );

      const chain = getChain(store);
      expect(
        chain?.type === "chain_of_thought" && chain.steps[0],
      ).toMatchObject({ kind: "tool", searchResults: { totalCount: 1 } });
    });

    it("stamps a save_entity step title from its saved-entity data part", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "save_entity",
        }),
      );
      store.dispatch(
        metabotActions.addAgentTextDelta({
          conversationId,
          text: "hi",
          blockId: "t1",
        }),
      );
      // the saved card's link only exists once the tool finishes
      store.dispatch(
        metabotActions.toolCallTitled({
          conversationId,
          toolCallId: "t1",
          title: "[Sales by Month](metabase://question/5)",
        }),
      );

      const chain = getChain(store);
      expect(
        chain?.type === "chain_of_thought" && chain.steps[0],
      ).toMatchObject({
        kind: "tool",
        name: "save_entity",
        title: "[Sales by Month](metabase://question/5)",
      });
    });

    it("backfills a title arriving on tool-input-available", () => {
      const store = createStreamingStore();
      store.dispatch(
        metabotActions.toolCallStart({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
        }),
      );
      store.dispatch(
        metabotActions.toolCallArgs({
          conversationId,
          toolCallId: "t1",
          toolName: "search",
          title: "Searching revenue",
          args: "{}",
        }),
      );

      const chain = getChain(store);
      expect(chain?.type === "chain_of_thought" && chain.steps).toEqual([
        expect.objectContaining({ kind: "tool", title: "Searching revenue" }),
      ]);
    });

    it("drops the streamed messages when a snapshot replaces the conversation", () => {
      const store = createTestStore({
        conversations: {
          ...createTestMetabotState().conversations,
          [conversationId]: createConversation({ conversationId }),
        },
      });
      startRequestlessAgentTurn(store, conversationId);
      store.dispatch(metabotActions.reasoningStart({ conversationId }));
      store.dispatch(
        metabotActions.setConversationSnapshot({
          conversationId,
          messages: [],
        }),
      );

      expect(getConvo(store)?.messages).toEqual([]);
    });
  });
});
