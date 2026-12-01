import type {
  MetabotMessage,
  MetabotMessagePart,
} from "metabase/metabot/state/types";
import type {
  ConversationDetail,
  MessageTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

export type TimelineMarkerKind = "user" | "tool" | "reply";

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
 * The timeline rows of the displayed `messages`, by `getTimelineRowKey`. The
 * times come from `conversation`: a user message has its `created_at` (none
 * when a fork copied it), a tool
 * call the submit time of its timing record, and a reply text the submit time
 * of the next tool call of the same reply, or the end of the reply when no
 * tool call follows.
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

  const rows = messages.flatMap((message) => {
    if (message.role === "user") {
      return [
        {
          key: getTimelineRowKey(message.id),
          kind: "user" as const,
          time: createdAtByMessageId.get(message.id) ?? null,
        },
      ];
    }
    const timing = timingByMessageId.get(message.id);
    return [
      ...message.parts.map((part, index) => ({
        key: getTimelineRowKey(message.id, part.id),
        ...getPartRow(part, message.parts.slice(index + 1), timing),
      })),
      { key: getTimelineRowKey(message.id), kind: null, time: null },
    ];
  });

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
