import {
  createMockMetabotChainOfThoughtPart,
  createMockMetabotTextPart,
  createMockMetabotToolCallPart,
  createMockParentedMessage,
} from "__support__/server-mocks";
import type {
  ConversationMessage,
  MessageTiming,
  ToolCallTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

import {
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

function toolCallTiming(call_id: string, created_at: string): ToolCallTiming {
  return {
    call_id,
    tool_name: "search",
    status: "ok",
    created_at,
    wait_ms: 10,
    duration_ms: 100,
    error_class: null,
    trace_id: null,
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
