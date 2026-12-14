import { hasMessageStatusRow } from "metabase/metabot/components/MetabotChat/status-row";
import type {
  MetabotMessage,
  MetabotMessagePart,
} from "metabase/metabot/state/types";
import type {
  ConversationDetail,
  LlmCallTiming,
  MessageTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

export type TimelineMarkerKind = "user" | "llm" | "tool" | "reply";

/**
 * One row of the conversation timeline. A row with no `kind` has no marker and
 * no time; the line only passes it.
 */
export type TimelineRow = {
  kind: TimelineMarkerKind | null;
  /** The time of the row as the API sent it, or null when nothing recorded one. */
  time: string | null;
  /** The line joins this row to the marker before it. */
  hasLineAbove: boolean;
  /** The line joins this row to the marker after it. */
  hasLineBelow: boolean;
};

type TimelineSource = Pick<ConversationDetail, "messages" | "timings">;

/**
 * The key of a row. A user message is one row. An agent message has one row
 * per part, and the row with no part is its status row.
 */
export function getTimelineRowKey(messageId: string, partId?: string): string {
  return partId == null ? messageId : `${messageId}/${partId}`;
}

/**
 * The key of the slot after the last part of a reply that renders no status
 * row. Only LLM call rows go there.
 */
export function getReplyEndRowKey(messageId: string): string {
  return `${messageId}/llm-call/end`;
}

/** The key of the row of one LLM call attempt of a reply. */
export function getLlmCallRowKey(messageId: string, llmCallId: number): string {
  return `${messageId}/llm-call/${llmCallId}`;
}

type ReplyStep = {
  /** The key of the row of the first part of the step. */
  rowKey: string;
  /** The ids of the tool calls of the step. */
  toolCallIds: string[];
  /** The LLM call attempts that asked for the tool calls of the step. */
  llmCallIds: Set<number>;
  /** The iteration of the step, or null when it has no tool calls. */
  iteration: number | null;
};

/**
 * A part that an LLM call writes. Tool calls and data parts are not: a data
 * part is the result of a tool call, so it stays in the step of the tool call.
 */
function isLlmOutputPart(part: MetabotMessagePart): boolean {
  return part.type === "text" || part.type === "chain_of_thought";
}

/**
 * The iteration of a step with tool calls: the iteration of the attempt that
 * asked for them, or, when no tool call links to an attempt, the iteration of
 * the last attempt that started before the first tool call of the step.
 */
function getStepIteration(
  step: ReplyStep,
  timing: MessageTiming,
  llmCallById: Map<number, LlmCallTiming>,
): number | null {
  const linkedIteration = [...step.llmCallIds]
    .map((llmCallId) => llmCallById.get(llmCallId)?.iteration)
    .find((iteration) => iteration != null);
  if (linkedIteration != null) {
    return linkedIteration;
  }

  const firstToolCall = timing.tool_calls.find(
    (toolCall) => toolCall.call_id === step.toolCallIds[0],
  );
  if (firstToolCall == null) {
    return null;
  }
  const toolCallTime = Date.parse(firstToolCall.created_at);
  const lastStarted = timing.llm_calls
    .filter((call) => Date.parse(call.started_at) <= toolCallTime)
    .reduce<LlmCallTiming | null>(
      (last, call) =>
        last == null ||
        Date.parse(call.started_at) >= Date.parse(last.started_at)
          ? call
          : last,
      null,
    );
  return lastStarted?.iteration ?? null;
}

/**
 * The steps of a reply. An LLM call writes texts and then asks for tool calls,
 * so a step is a run of parts that ends with its tool calls and their data
 * parts. The next step starts at the next part that an LLM call writes, or at
 * a tool call that another LLM call asked for.
 */
function getReplySteps(
  message: MetabotMessage,
  timing: MessageTiming,
): ReplyStep[] {
  const toolCallById = new Map(
    timing.tool_calls.map((toolCall) => [toolCall.call_id, toolCall]),
  );
  const llmCallById = new Map(timing.llm_calls.map((call) => [call.id, call]));
  const steps: ReplyStep[] = [];

  for (const part of message.parts) {
    const current = steps.at(-1);
    const llmCallId =
      part.type === "tool_call"
        ? toolCallById.get(part.id)?.llm_call_id
        : undefined;
    const isNewStep =
      current == null ||
      (current.toolCallIds.length > 0 && isLlmOutputPart(part)) ||
      // a tool call that another LLM call asked for, with no text before it
      (llmCallId != null &&
        current.llmCallIds.size > 0 &&
        !current.llmCallIds.has(llmCallId));
    if (isNewStep) {
      steps.push({
        rowKey: getTimelineRowKey(message.id, part.id),
        toolCallIds: [],
        llmCallIds: new Set(),
        iteration: null,
      });
    }
    const step = steps[steps.length - 1];
    if (part.type === "tool_call") {
      step.toolCallIds.push(part.id);
    }
    if (llmCallId != null) {
      step.llmCallIds.add(llmCallId);
    }
  }
  return steps.map((step) => ({
    ...step,
    iteration: getStepIteration(step, timing, llmCallById),
  }));
}

/**
 * The key of the row before which the attempts with no step of their own go:
 * the first part after the last step with tool calls, else the status row,
 * else the end slot.
 */
function getReplyFinalRowKey(
  message: MetabotMessage,
  steps: ReplyStep[],
): string {
  const lastStep = steps.at(-1);
  if (lastStep != null && lastStep.toolCallIds.length === 0) {
    return lastStep.rowKey;
  }
  return hasMessageStatusRow(message.status, message.parts.length)
    ? getTimelineRowKey(message.id)
    : getReplyEndRowKey(message.id);
}

/**
 * The LLM call attempts of a reply, by the key of the row they go before. An
 * attempt goes before the step whose tool calls it asked for. An attempt that
 * asked for none, as a failed one or the one that wrote the final text, goes
 * before the first step of the same or a later iteration, or else before the
 * first part after the last step with tool calls, or else before the status row of the
 * reply, or else in the end slot. All parts count as shown, as in debug mode.
 */
function getReplyLlmCallsByRowKey(
  message: MetabotMessage,
  timing: MessageTiming | undefined,
): Map<string, LlmCallTiming[]> {
  const callsByRowKey = new Map<string, LlmCallTiming[]>();
  if (timing == null || timing.llm_calls.length === 0) {
    return callsByRowKey;
  }

  const steps = getReplySteps(message, timing);
  const finalRowKey = getReplyFinalRowKey(message, steps);

  for (const call of timing.llm_calls) {
    const step =
      steps.find(({ llmCallIds }) => llmCallIds.has(call.id)) ??
      (call.iteration == null
        ? undefined
        : steps.find(
            ({ iteration }) =>
              iteration != null && iteration >= (call.iteration ?? 0),
          ));
    const rowKey = step?.rowKey ?? finalRowKey;
    callsByRowKey.set(rowKey, [...(callsByRowKey.get(rowKey) ?? []), call]);
  }
  return callsByRowKey;
}

/**
 * The LLM call attempts of the displayed `messages`, by the key of the row they
 * go before. Each attempt is a row of its own, by `getLlmCallRowKey`.
 */
export function getLlmCallsByRowKey(
  messages: MetabotMessage[],
  conversation: Pick<ConversationDetail, "timings">,
): Map<string, LlmCallTiming[]> {
  const timingByMessageId = new Map(
    conversation.timings.map((timing) => [timing.message_id, timing]),
  );
  return new Map(
    messages
      .filter((message) => message.role !== "user")
      .flatMap((message) => [
        ...getReplyLlmCallsByRowKey(message, timingByMessageId.get(message.id)),
      ]),
  );
}

function getPartRow(
  part: MetabotMessagePart,
  laterParts: MetabotMessagePart[],
  timing: MessageTiming | undefined,
): Pick<TimelineRow, "kind" | "time"> {
  const getToolCallTime = (callId: string) =>
    timing?.tool_calls.find((toolCall) => toolCall.call_id === callId)
      ?.created_at ?? null;

  if (part.type === "tool_call") {
    return { kind: "tool", time: getToolCallTime(part.id) };
  }
  if (part.type === "text") {
    // The LLM call that wrote a text also asked for the tool call after it, so
    // the submit of that call is the end of the text.
    const nextToolCall = laterParts.find(({ type }) => type === "tool_call");
    return {
      kind: "reply",
      time: nextToolCall
        ? getToolCallTime(nextToolCall.id)
        : (timing?.finished_at ?? null),
    };
  }
  return { kind: null, time: null };
}

/**
 * The timeline row beside a block that follows `previous` and has no row of
 * its own, as the fork boundary: no marker and no time. The line passes it
 * when it joins `previous` to a later marker.
 */
export function getTimelinePassRow(previous: TimelineRow): TimelineRow {
  return {
    kind: null,
    time: null,
    hasLineAbove: previous.hasLineBelow,
    hasLineBelow: previous.hasLineBelow,
  };
}

/**
 * The timeline rows of the displayed `messages`, by `getTimelineRowKey`, and
 * the rows of their LLM call attempts, by `getLlmCallRowKey`. The times come
 * from `conversation`: a user message has its `created_at` (none when a fork
 * copied it), an LLM call attempt its start, a tool call the submit time of its
 * timing record, and a reply text the submit time of the next tool call of the
 * same reply, or the end of the reply when no tool call follows.
 */
export function getTimelineRows(
  messages: MetabotMessage[],
  conversation: TimelineSource,
): Map<string, TimelineRow> {
  const createdAtByMessageId = new Map(
    conversation.messages.map(({ id, created_at }) => [id, created_at]),
  );
  const timingByMessageId = new Map(
    conversation.timings.map((timing) => [timing.message_id, timing]),
  );

  const rows = messages.flatMap(
    (message): (Pick<TimelineRow, "kind" | "time"> & { key: string })[] => {
      if (message.role === "user") {
        return [
          {
            key: getTimelineRowKey(message.id),
            kind: "user",
            time: createdAtByMessageId.get(message.id) ?? null,
          },
        ];
      }
      const timing = timingByMessageId.get(message.id);
      const llmCallsByRowKey = getReplyLlmCallsByRowKey(message, timing);
      const getLlmCallRows = (rowKey: string) =>
        (llmCallsByRowKey.get(rowKey) ?? []).map((call) => ({
          key: getLlmCallRowKey(message.id, call.id),
          kind: "llm" as const,
          time: call.started_at,
        }));
      const statusRowKey = getTimelineRowKey(message.id);
      return [
        ...message.parts.flatMap((part, index) => {
          const key = getTimelineRowKey(message.id, part.id);
          return [
            ...getLlmCallRows(key),
            {
              key,
              ...getPartRow(part, message.parts.slice(index + 1), timing),
            },
          ];
        }),
        ...getLlmCallRows(statusRowKey),
        { key: statusRowKey, kind: null, time: null },
        ...getLlmCallRows(getReplyEndRowKey(message.id)),
      ];
    },
  );

  const firstMarkerIndex = rows.findIndex(({ kind }) => kind != null);
  const lastMarkerIndex = rows.findLastIndex(({ kind }) => kind != null);

  return new Map(
    rows.map(({ key, kind, time }, index) => [
      key,
      {
        kind,
        time,
        hasLineAbove: index > firstMarkerIndex && index <= lastMarkerIndex,
        hasLineBelow: index >= firstMarkerIndex && index < lastMarkerIndex,
      },
    ]),
  );
}
