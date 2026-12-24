import { c } from "ttag";

import { dayjs } from "metabase/dayjs";
import { ProviderTypeMark } from "metabase/metabot/components/AIProviderConfigurationForm";
import { useSetting } from "metabase/settings";
import { Flex, Icon, Text, Tooltip, UnstyledButton } from "metabase/ui";
import {
  DEFAULT_DATE_STYLE,
  DEFAULT_TIME_STYLE,
  getTimeFormatFromStyle,
} from "metabase/utils/formatting/datetime-utils";
import type {
  LlmCallTiming,
  ToolCallTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";
import type { DateFormattingSettings } from "metabase-types/api";

import S from "./ConversationTimeline.module.css";
import {
  getLlmCallModelLabel,
  getLlmCallTimingDetail,
  getLlmCallTimingSummary,
  getLlmCallTokensLabel,
} from "./llm-call-timing";
import type { TimelineRow } from "./timeline";
import {
  getToolCallTimingDetail,
  getToolCallTimingSummary,
} from "./tool-call-timing";

const PROVIDER_MARK_SIZE = 16;

function getClockFormat(formatting?: DateFormattingSettings): string {
  return getTimeFormatFromStyle(
    formatting?.time_style ?? DEFAULT_TIME_STYLE,
    "seconds",
  );
}

/** The time of day of `time` with seconds, in the browser time zone. */
export function formatTimelineTime(
  time: string,
  formatting?: DateFormattingSettings,
): string {
  return dayjs(time).format(getClockFormat(formatting));
}

/** The date and the time of day of `time` with seconds, in the browser time zone. */
export function formatTimelineDateTime(
  time: string,
  formatting?: DateFormattingSettings,
): string {
  const dateFormat = (formatting?.date_style ?? DEFAULT_DATE_STYLE).replace(
    /\//g,
    formatting?.date_separator ?? "/",
  );
  return dayjs(time).format(`${dateFormat}, ${getClockFormat(formatting)}`);
}

/**
 * The timeline cell of one transcript row: the time of the row, its marker,
 * and the line that joins it to the markers of the rows around it.
 */
export function TimelineEntry({ row }: { row: TimelineRow }) {
  const formatting = useSetting("custom-formatting")?.["type/Temporal"];

  return (
    <div
      className={S.entry}
      data-testid={row.kind ? "conversation-timeline-entry" : undefined}
      data-kind={row.kind ?? undefined}
      data-line-above={row.hasLineAbove || undefined}
      data-line-below={row.hasLineBelow || undefined}
    >
      {row.kind && (
        <div className={S.head}>
          {row.time && (
            <time
              className={S.time}
              dateTime={row.time}
              title={formatTimelineDateTime(row.time, formatting)}
            >
              {formatTimelineTime(row.time, formatting)}
            </time>
          )}
          <span className={S.marker} />
        </div>
      )}
    </div>
  );
}

/** The time a tool call took, for the right edge of its transcript row. */
export function ToolCallRowTiming({ timing }: { timing: ToolCallTiming }) {
  const summary = getToolCallTimingSummary(timing);
  const detail = getToolCallTimingDetail(timing);

  if (summary == null) {
    return null;
  }

  return (
    <Tooltip label={detail} disabled={detail == null || detail === summary}>
      <Text
        size="sm"
        c="text-secondary"
        className={S.toolCallTiming}
        data-testid="tool-call-row-timing"
      >
        {summary}
      </Text>
    </Tooltip>
  );
}

/**
 * The transcript row of one LLM call attempt: the model, the tokens, and the
 * time the call took.
 */
export function LlmCallRow({ call }: { call: LlmCallTiming }) {
  const { prefix, name } = getLlmCallModelLabel(call);
  const tokens = getLlmCallTokensLabel(call);
  const summary = getLlmCallTimingSummary(call);
  const detail = getLlmCallTimingDetail(call);

  return (
    <Flex
      className={S.llmCall}
      p="sm"
      pl="lg"
      bd="1px solid var(--mb-color-border-neutral)"
      bdrs="xs"
      align="center"
      justify="space-between"
      gap="sm"
      data-testid="llm-call-row"
    >
      <Flex align="center" gap="sm" miw={0}>
        <Flex flex="0 0 auto" data-testid="llm-call-provider-mark">
          {call.provider ? (
            <ProviderTypeMark type={call.provider} size={PROVIDER_MARK_SIZE} />
          ) : (
            <Icon name="ai" c="text-secondary" />
          )}
        </Flex>
        <Flex miw={0} title={`${prefix}${name}`} data-testid="llm-call-model">
          {prefix && (
            <Text c="text-secondary" truncate className={S.llmCallProvider}>
              {prefix}
            </Text>
          )}
          <Text fw="bold" truncate className={S.llmCallModel}>
            {name}
          </Text>
        </Flex>
        {tokens && (
          <Text
            size="sm"
            c="text-secondary"
            className={S.nowrap}
            data-testid="llm-call-tokens"
          >
            {tokens}
          </Text>
        )}
      </Flex>
      {summary && <LlmCallTimingLabel summary={summary} detail={detail} />}
    </Flex>
  );
}

/**
 * The time or status of an LLM call. With `detail`, the label is a button that
 * shows `detail` in a tooltip on hover and on keyboard focus. The tooltip adds
 * `aria-describedby` to the button only while it is open, so the accessible
 * name of the button holds `detail` too: the details are there when the tooltip
 * is closed.
 */
function LlmCallTimingLabel({
  summary,
  detail,
}: {
  summary: string;
  detail: string | null;
}) {
  if (detail == null) {
    return (
      <Text
        size="sm"
        c="text-secondary"
        className={S.llmCallTiming}
        data-testid="llm-call-row-timing"
      >
        {summary}
      </Text>
    );
  }

  return (
    <Tooltip label={detail}>
      <UnstyledButton
        className={S.llmCallTiming}
        aria-label={c("{0} is the status of an LLM call, {1} its details")
          .t`${summary}: ${detail}`}
      >
        <Text size="sm" c="text-secondary" data-testid="llm-call-row-timing">
          {summary}
        </Text>
      </UnstyledButton>
    </Tooltip>
  );
}
