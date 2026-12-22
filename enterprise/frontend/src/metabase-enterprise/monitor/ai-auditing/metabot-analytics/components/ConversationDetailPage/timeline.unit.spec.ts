import {
  createMockMetabotChainOfThoughtPart,
  createMockMetabotGeneratedCardPart,
  createMockMetabotTextPart,
  createMockMetabotToolCallPart,
  createMockParentedMessage,
} from "__support__/server-mocks";
import type { MetabotAgentDataPartMessage } from "metabase/metabot/state/types";
import type {
  ConversationMessage,
  LlmCallTiming,
  MessageTiming,
  ToolCallTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

import {
  getLlmCallRowKey,
  getLlmCallsByRowKey,
  getReplyEndRowKey,
  getTimelinePassRow,
  getTimelineRowKey,
  getTimelineRows,
} from "./timeline";

const USER_TIME = "2026-01-01T00:00:00Z";
const FIRST_CALL_TIME = "2026-01-01T00:00:05Z";
const SECOND_CALL_TIME = "2026-01-01T00:00:08Z";
const FINISH_TIME = "2026-01-01T00:00:12Z";

function message(
  id: string,
  opts: Parameters<typeof createMockParentedMessage>[2],
): ConversationMessage {
  return {
    ...createMockParentedMessage(id, null, opts),
    created_at: USER_TIME,
  };
}

const user = message("u1", {
  role: "user",
  parts: [{ id: "u1-text", role: "user", type: "text", message: "question" }],
});

const text = (id: string) => createMockMetabotTextPart({ id });
const toolCall = (id: string) => createMockMetabotToolCallPart({ id });

function toolCallTiming(
  call_id: string,
  created_at: string,
  llm_call_id: number | null = null,
): ToolCallTiming {
  return {
    call_id,
    llm_call_id,
    tool_name: "search",
    status: "ok",
    created_at,
    wait_ms: 10,
    duration_ms: 100,
    error_class: null,
    trace_id: null,
  };
}

function llmCallTiming(
  id: number,
  iteration: number | null,
  opts: Partial<LlmCallTiming> = {},
): LlmCallTiming {
  return {
    id,
    iteration,
    attempt: 1,
    provider: "anthropic",
    model: "anthropic/claude-sonnet-5-5",
    status: "ok",
    started_at: `2026-01-01T00:00:0${id}Z`,
    duration_ms: 500,
    error_class: null,
    retry_delay_ms: null,
    trace_id: null,
    tokens: 100,
    cached_tokens: 50,
    ...opts,
  };
}

function messageTiming(opts: Partial<MessageTiming>): MessageTiming {
  return {
    message_id: "a1",
    started_at: USER_TIME,
    finished_at: FINISH_TIME,
    duration_ms: 12000,
    llm_calls: [],
    tool_calls: [],
    ...opts,
  };
}

interface SetupOpts {
  messages: ConversationMessage[];
  timings?: MessageTiming[];
}

function setup({ messages, timings = [] }: SetupOpts) {
  const rows = getTimelineRows(messages, { messages, timings });
  const getRow = (messageId: string, partId?: string) =>
    rows.get(getTimelineRowKey(messageId, partId));
  return { rows, getRow };
}

describe("getTimelineRows", () => {
  it("gives a user message the time the server stored it", () => {
    const { getRow } = setup({ messages: [user] });

    expect(getRow("u1")).toMatchObject({ kind: "user", time: USER_TIME });
  });

  it("gives a tool call the submit time of its timing record", () => {
    const reply = message("a1", { parts: [toolCall("call-1")] });
    const { getRow } = setup({
      messages: [user, reply],
      timings: [
        messageTiming({
          tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME)],
        }),
      ],
    });

    expect(getRow("a1", "call-1")).toMatchObject({
      kind: "tool",
      time: FIRST_CALL_TIME,
    });
  });

  it("gives each text before a tool call the submit time of the next tool call", () => {
    const reply = message("a1", {
      parts: [
        text("text-1"),
        text("text-2"),
        toolCall("call-1"),
        text("text-3"),
        toolCall("call-2"),
      ],
    });
    const { getRow } = setup({
      messages: [user, reply],
      timings: [
        messageTiming({
          tool_calls: [
            toolCallTiming("call-1", FIRST_CALL_TIME),
            toolCallTiming("call-2", SECOND_CALL_TIME),
          ],
        }),
      ],
    });

    expect(getRow("a1", "text-1")).toMatchObject({
      kind: "reply",
      time: FIRST_CALL_TIME,
    });
    expect(getRow("a1", "text-2")?.time).toBe(FIRST_CALL_TIME);
    expect(getRow("a1", "text-3")?.time).toBe(SECOND_CALL_TIME);
  });

  it("gives a text after the last tool call the end of the reply", () => {
    const reply = message("a1", {
      parts: [toolCall("call-1"), text("text-1")],
    });
    const { getRow } = setup({
      messages: [user, reply],
      timings: [
        messageTiming({
          tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME)],
        }),
      ],
    });

    expect(getRow("a1", "text-1")).toMatchObject({
      kind: "reply",
      time: FINISH_TIME,
    });
  });

  it("gives a text no time when the next tool call has no timing record", () => {
    const reply = message("a1", {
      parts: [text("text-1"), toolCall("call-1")],
    });
    const { getRow } = setup({
      messages: [user, reply],
      timings: [messageTiming({ tool_calls: [] })],
    });

    expect(getRow("a1", "text-1")).toMatchObject({ kind: "reply", time: null });
  });

  it("gives the last text no time when the reply has no end", () => {
    const reply = message("a1", { parts: [text("text-1")] });
    const { getRow } = setup({
      messages: [user, reply],
      timings: [messageTiming({ finished_at: null })],
    });

    expect(getRow("a1", "text-1")).toMatchObject({ kind: "reply", time: null });
  });

  it("keeps the markers and the user times of a conversation with no timings", () => {
    const reply = message("a1", {
      parts: [toolCall("call-1"), text("text-1")],
    });
    const { getRow } = setup({ messages: [user, reply] });

    expect(getRow("u1")).toMatchObject({ kind: "user", time: USER_TIME });
    expect(getRow("a1", "call-1")).toMatchObject({ kind: "tool", time: null });
    expect(getRow("a1", "text-1")).toMatchObject({ kind: "reply", time: null });
  });

  it("gives a part that is no text and no tool call a row with no marker", () => {
    const reply = message("a1", {
      parts: [createMockMetabotChainOfThoughtPart({ id: "cot" }), text("t")],
    });
    const { getRow } = setup({ messages: [user, reply] });

    expect(getRow("a1", "cot")).toEqual({
      kind: null,
      time: null,
      hasLineAbove: true,
      hasLineBelow: true,
    });
  });

  it("draws the line from the first marker to the last marker only", () => {
    const reply = message("a1", { parts: [toolCall("call-1"), text("t")] });
    const { getRow } = setup({ messages: [user, reply] });

    expect(getRow("u1")).toMatchObject({
      hasLineAbove: false,
      hasLineBelow: true,
    });
    expect(getRow("a1", "call-1")).toMatchObject({
      hasLineAbove: true,
      hasLineBelow: true,
    });
    expect(getRow("a1", "t")).toMatchObject({
      hasLineAbove: true,
      hasLineBelow: false,
    });
    // the status row of the last reply is after the last marker
    expect(getRow("a1")).toMatchObject({
      kind: null,
      hasLineAbove: false,
      hasLineBelow: false,
    });
  });

  it("has rows for the displayed messages only", () => {
    const hidden = message("a0", { parts: [text("old")] });
    const shown = message("a1", { parts: [text("new")] });
    const rows = getTimelineRows([user, shown], {
      messages: [user, hidden, shown],
      timings: [],
    });

    expect(rows.has(getTimelineRowKey("a0", "old"))).toBe(false);
    expect(rows.has(getTimelineRowKey("a1", "new"))).toBe(true);
  });
});

describe("getTimelinePassRow", () => {
  it("passes the line through when the row before it has a line below", () => {
    const reply = message("a1", { parts: [text("t")] });
    const next = message("u2", { role: "user" });
    const { getRow } = setup({ messages: [user, reply, next] });

    expect(getTimelinePassRow(getRow("a1")!)).toEqual({
      kind: null,
      time: null,
      hasLineAbove: true,
      hasLineBelow: true,
    });
  });

  it("has no line after the last marker", () => {
    const reply = message("a1", { parts: [text("t")] });
    const { getRow } = setup({ messages: [user, reply] });

    expect(getTimelinePassRow(getRow("a1")!)).toEqual({
      kind: null,
      time: null,
      hasLineAbove: false,
      hasLineBelow: false,
    });
  });
});

describe("LLM call rows", () => {
  const llmKey = (id: number) => getLlmCallRowKey("a1", id);
  const partKey = (partId?: string) => getTimelineRowKey("a1", partId);
  const endKey = getReplyEndRowKey("a1");

  interface ReplySetupOpts {
    parts: NonNullable<Parameters<typeof message>[1]>["parts"];
    status?: NonNullable<Parameters<typeof message>[1]>["status"];
    timing: Partial<MessageTiming>;
  }

  function setupReply({ parts, status, timing }: ReplySetupOpts) {
    const reply = message("a1", { parts, status });
    const messages = [user, reply];
    const timings = [messageTiming(timing)];
    const rows = getTimelineRows(messages, { messages, timings });
    const callsByRowKey = getLlmCallsByRowKey(messages, { timings });
    const getCallIds = (rowKey: string) =>
      callsByRowKey.get(rowKey)?.map(({ id }) => id);
    return { rows, keys: [...rows.keys()], getCallIds };
  }

  it("puts each attempt before the step whose tool calls it asked for, and the last one before the final text", () => {
    const { keys, rows, getCallIds } = setupReply({
      parts: [
        toolCall("call-1"),
        text("text-1"),
        toolCall("call-2"),
        text("text-2"),
      ],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2),
          llmCallTiming(3, 3),
        ],
        tool_calls: [
          toolCallTiming("call-1", FIRST_CALL_TIME, 1),
          toolCallTiming("call-2", SECOND_CALL_TIME, 2),
        ],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("text-1"),
      partKey("call-2"),
      llmKey(3),
      partKey("text-2"),
      partKey(),
    ]);
    expect(getCallIds(partKey("call-1"))).toEqual([1]);
    expect(getCallIds(partKey("text-1"))).toEqual([2]);
    expect(getCallIds(partKey("text-2"))).toEqual([3]);
    expect(rows.get(llmKey(2))).toMatchObject({
      kind: "llm",
      time: "2026-01-01T00:00:02Z",
    });
  });

  it("puts a failed attempt and its retry before the same step, in their order", () => {
    const { getCallIds, rows } = setupReply({
      parts: [toolCall("call-1"), text("text-1")],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1, { status: "error", tokens: null }),
          llmCallTiming(2, 1, { attempt: 2 }),
          llmCallTiming(3, 2),
        ],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 2)],
      },
    });

    expect(getCallIds(partKey("call-1"))).toEqual([1, 2]);
    expect(getCallIds(partKey("text-1"))).toEqual([3]);
    expect(rows.get(llmKey(1))?.kind).toBe("llm");
  });

  it("puts a last attempt that wrote no part before the status row of a reply that shows one", () => {
    const { keys, getCallIds } = setupReply({
      parts: [toolCall("call-1")],
      status: { type: "aborted" },
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2, { status: "error" }),
        ],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 1)],
      },
    });

    expect(getCallIds(partKey())).toEqual([2]);
    expect(getCallIds(endKey)).toBeUndefined();
    expect(keys.slice(-2)).toEqual([llmKey(2), partKey()]);
  });

  it("puts a last attempt that wrote no part of a done reply in the end slot, as the last marker", () => {
    const { keys, rows, getCallIds } = setupReply({
      parts: [toolCall("call-1")],
      status: { type: "done" },
      timing: {
        llm_calls: [llmCallTiming(1, 1), llmCallTiming(2, 2)],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 1)],
      },
    });

    expect(getCallIds(endKey)).toEqual([2]);
    expect(getCallIds(partKey())).toBeUndefined();
    expect(keys.slice(-3)).toEqual([partKey("call-1"), partKey(), llmKey(2)]);
    expect(rows.get(partKey("call-1"))).toMatchObject({ hasLineBelow: true });
    expect(rows.get(llmKey(2))).toMatchObject({
      hasLineAbove: true,
      hasLineBelow: false,
    });
  });

  it("starts a step at a tool call that another LLM call asked for, with no text before it", () => {
    const { keys } = setupReply({
      parts: [
        toolCall("call-1"),
        toolCall("call-2"),
        toolCall("call-3"),
        text("text-1"),
      ],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2),
          llmCallTiming(3, 3),
        ],
        tool_calls: [
          toolCallTiming("call-1", FIRST_CALL_TIME, 1),
          toolCallTiming("call-2", SECOND_CALL_TIME, 2),
          toolCallTiming("call-3", SECOND_CALL_TIME, 2),
        ],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("call-2"),
      partKey("call-3"),
      llmKey(3),
      partKey("text-1"),
      partKey(),
    ]);
  });

  it.each([
    { linkA: 1, linkB: 2 },
    { linkA: null, linkB: 2 },
    { linkA: 1, linkB: null },
    { linkA: null, linkB: null },
  ])(
    "starts a step at a tool call of the next iteration with no text before it (links $linkA and $linkB)",
    ({ linkA, linkB }) => {
      const { keys } = setupReply({
        parts: [toolCall("call-a"), toolCall("call-b"), text("text-1")],
        timing: {
          llm_calls: [
            llmCallTiming(1, 1, { started_at: "2026-01-01T00:00:01Z" }),
            llmCallTiming(2, 2, { started_at: "2026-01-01T00:00:09Z" }),
            llmCallTiming(3, 3, { started_at: "2026-01-01T00:00:14Z" }),
          ],
          tool_calls: [
            toolCallTiming("call-a", "2026-01-01T00:00:05Z", linkA),
            toolCallTiming("call-b", "2026-01-01T00:00:12Z", linkB),
          ],
        },
      });

      expect(keys).toEqual([
        "u1",
        llmKey(1),
        partKey("call-a"),
        llmKey(2),
        partKey("call-b"),
        llmKey(3),
        partKey("text-1"),
        partKey(),
      ]);
    },
  );

  it.each([
    { linkA: 1, linkB: null },
    { linkA: null, linkB: null },
  ])(
    "keeps the tool calls of one iteration in one step (links $linkA and $linkB)",
    ({ linkA, linkB }) => {
      const { keys } = setupReply({
        parts: [toolCall("call-a"), toolCall("call-b"), text("text-1")],
        timing: {
          llm_calls: [
            llmCallTiming(1, 1, { started_at: "2026-01-01T00:00:01Z" }),
            llmCallTiming(2, 2, { started_at: "2026-01-01T00:00:09Z" }),
          ],
          tool_calls: [
            toolCallTiming("call-a", "2026-01-01T00:00:05Z", linkA),
            toolCallTiming("call-b", "2026-01-01T00:00:06Z", linkB),
          ],
        },
      });

      expect(keys).toEqual([
        "u1",
        llmKey(1),
        partKey("call-a"),
        partKey("call-b"),
        llmKey(2),
        partKey("text-1"),
        partKey(),
      ]);
    },
  );

  it("starts a step at a chain of thought after a tool call", () => {
    const { getCallIds } = setupReply({
      parts: [
        toolCall("call-1"),
        createMockMetabotChainOfThoughtPart({ id: "thought-1" }),
        toolCall("call-2"),
        text("text-1"),
      ],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2),
          llmCallTiming(3, 3),
        ],
        tool_calls: [
          toolCallTiming("call-1", FIRST_CALL_TIME, 1),
          toolCallTiming("call-2", SECOND_CALL_TIME, 2),
        ],
      },
    });

    expect(getCallIds(partKey("thought-1"))).toEqual([2]);
    expect(getCallIds(partKey("text-1"))).toEqual([3]);
  });

  it("keeps a data part in the step of the tool call before it, and puts the next attempt after it", () => {
    const chart = createMockMetabotGeneratedCardPart({ id: "chart-1" });
    const { keys, getCallIds } = setupReply({
      parts: [toolCall("call-1"), chart, text("text-1")],
      timing: {
        llm_calls: [llmCallTiming(1, 1), llmCallTiming(2, 2)],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 1)],
      },
    });

    expect(getCallIds(partKey("text-1"))).toEqual([2]);
    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      partKey("chart-1"),
      llmKey(2),
      partKey("text-1"),
      partKey(),
    ]);
  });

  it("keeps a data part in the step of the tool call before it when a tool call of the next attempt follows", () => {
    const chart = createMockMetabotGeneratedCardPart({ id: "chart-1" });
    const { keys } = setupReply({
      parts: [toolCall("call-1"), chart, toolCall("call-2"), text("text-1")],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2),
          llmCallTiming(3, 3),
        ],
        tool_calls: [
          toolCallTiming("call-1", FIRST_CALL_TIME, 1),
          toolCallTiming("call-2", SECOND_CALL_TIME, 2),
        ],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      partKey("chart-1"),
      llmKey(2),
      partKey("call-2"),
      llmKey(3),
      partKey("text-1"),
      partKey(),
    ]);
  });

  it("keeps a data part with array data in the step of the tool call before it", () => {
    const todoList: MetabotAgentDataPartMessage = {
      id: "todo-1",
      role: "agent",
      type: "data_part",
      part: { type: "data-todo_list", data: [] },
    };
    const { keys } = setupReply({
      parts: [toolCall("call-1"), todoList, text("text-1")],
      timing: {
        llm_calls: [llmCallTiming(1, 1), llmCallTiming(2, 2)],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 1)],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      partKey("todo-1"),
      llmKey(2),
      partKey("text-1"),
      partKey(),
    ]);
  });

  it("gives a step whose tool calls have no link the iteration of the last attempt that started before them", () => {
    const { keys } = setupReply({
      parts: [
        toolCall("call-1"),
        text("text-1"),
        toolCall("call-2"),
        text("text-2"),
      ],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1, { started_at: "2026-01-01T00:00:01Z" }),
          llmCallTiming(2, 2, { started_at: "2026-01-01T00:00:06Z" }),
          llmCallTiming(3, 3, { started_at: "2026-01-01T00:00:09Z" }),
        ],
        tool_calls: [
          toolCallTiming("call-1", FIRST_CALL_TIME, null),
          toolCallTiming("call-2", SECOND_CALL_TIME, 2),
        ],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("text-1"),
      partKey("call-2"),
      llmKey(3),
      partKey("text-2"),
      partKey(),
    ]);
  });

  it("puts an attempt before its tool call when the tool call has no timing record", () => {
    const { keys, getCallIds } = setupReply({
      parts: [toolCall("call-1")],
      status: { type: "done" },
      timing: { llm_calls: [llmCallTiming(1, 1)], tool_calls: [] },
    });

    expect(keys).toEqual(["u1", llmKey(1), partKey("call-1"), partKey()]);
    expect(getCallIds(endKey)).toBeUndefined();
  });

  it("puts a failed attempt before the text and the cut-off tool call it wrote, which has no timing record", () => {
    const { keys } = setupReply({
      parts: [toolCall("call-1"), text("text-1"), toolCall("cut-off")],
      status: { type: "done" },
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2, { status: "error" }),
        ],
        tool_calls: [toolCallTiming("call-1", FIRST_CALL_TIME, 1)],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("text-1"),
      partKey("cut-off"),
      partKey(),
    ]);
  });

  it("gives a step with no timing record the iteration between the iterations of the steps around it", () => {
    const { keys } = setupReply({
      parts: [
        toolCall("call-1"),
        text("text-1"),
        toolCall("call-2"),
        text("text-2"),
      ],
      timing: {
        llm_calls: [
          llmCallTiming(1, 1),
          llmCallTiming(2, 2),
          llmCallTiming(3, 3),
        ],
        tool_calls: [toolCallTiming("call-2", SECOND_CALL_TIME, 2)],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("text-1"),
      partKey("call-2"),
      llmKey(3),
      partKey("text-2"),
      partKey(),
    ]);
  });

  it("keeps the attempt that wrote the final text before it when a tool call has no timing record", () => {
    const { keys } = setupReply({
      parts: [toolCall("call-1"), text("text-1")],
      timing: {
        llm_calls: [llmCallTiming(1, 1), llmCallTiming(2, 2)],
        tool_calls: [],
      },
    });

    expect(keys).toEqual([
      "u1",
      llmKey(1),
      partKey("call-1"),
      llmKey(2),
      partKey("text-1"),
      partKey(),
    ]);
  });

  it("joins the LLM call rows to the line", () => {
    const { rows } = setupReply({
      parts: [text("text-1")],
      timing: {
        llm_calls: [llmCallTiming(1, 1)],
      },
    });

    expect(rows.get("u1")).toMatchObject({ hasLineBelow: true });
    expect(rows.get(llmKey(1))).toMatchObject({
      hasLineAbove: true,
      hasLineBelow: true,
    });
    expect(rows.get(partKey("text-1"))).toMatchObject({
      hasLineAbove: true,
      hasLineBelow: false,
    });
  });

  it("has no LLM call rows for a reply with no recorded calls", () => {
    const { keys, getCallIds } = setupReply({
      parts: [text("text-1")],
      timing: {},
    });

    expect(keys).toEqual(["u1", partKey("text-1"), partKey()]);
    expect(getCallIds(partKey("text-1"))).toBeUndefined();
  });
});
