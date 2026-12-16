import { c, msgid, ngettext, t } from "ttag";

import { formatNumber } from "metabase/utils/formatting";
import { formatDurationLong } from "metabase/utils/formatting/duration";
import type { LlmCallTiming } from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

/**
 * The model reference of an LLM call split for display: the part up to and
 * with its last `/`, which starts with the connection key, and the model name
 * after it.
 */
export function getLlmCallModelLabel(call: LlmCallTiming): {
  prefix: string;
  name: string;
} {
  if (call.model == null) {
    return { prefix: "", name: call.provider ?? t`Unknown model` };
  }
  const nameStart = call.model.lastIndexOf("/") + 1;
  return {
    prefix: call.model.slice(0, nameStart),
    name: call.model.slice(nameStart),
  };
}

/**
 * The tokens of an LLM call: the tokens not served from the provider cache
 * and, when there are any, the cached tokens. Null with no usage record.
 */
export function getLlmCallTokensLabel(call: LlmCallTiming): string | null {
  if (call.tokens == null) {
    return null;
  }
  const tokens = formatNumber(call.tokens);
  if (!call.cached_tokens) {
    return ngettext(msgid`${tokens} token`, `${tokens} tokens`, call.tokens);
  }
  const cached = formatNumber(call.cached_tokens);
  return ngettext(
    msgid`${tokens} token · ${cached} cached`,
    `${tokens} tokens · ${cached} cached`,
    call.tokens,
  );
}

/**
 * The time an LLM call took, or its status when it did not end well, for an
 * aborted call with the time it ran. Null while the call runs.
 */
export function getLlmCallTimingSummary(call: LlmCallTiming): string | null {
  if (call.status === "error") {
    return t`Failed`;
  }
  if (call.status === "aborted") {
    if (call.duration_ms == null) {
      return t`Aborted`;
    }
    const duration = formatDurationLong(call.duration_ms);
    return t`Aborted after ${duration}`;
  }
  if (call.duration_ms == null) {
    return null;
  }
  const duration = formatDurationLong(call.duration_ms);
  return t`Took ${duration}`;
}

/**
 * The details of a failed LLM call for a tooltip: the error, the time it took,
 * and the wait before the retry. Null for any other call.
 */
export function getLlmCallTimingDetail(call: LlmCallTiming): string | null {
  if (call.status !== "error") {
    return null;
  }
  const error = call.error_class ?? t`Unknown error`;
  const duration =
    call.duration_ms != null ? formatDurationLong(call.duration_ms) : null;
  const delay =
    call.retry_delay_ms != null
      ? formatDurationLong(call.retry_delay_ms)
      : null;
  if (duration != null && delay != null) {
    return c("{0} is an error name, {1} and {2} are durations")
      .t`${error} · Took ${duration} · Retried after ${delay}`;
  }
  if (duration != null) {
    return c("{0} is an error name, {1} is a duration")
      .t`${error} · Took ${duration}`;
  }
  if (delay != null) {
    return c("{0} is an error name, {1} is a duration")
      .t`${error} · Retried after ${delay}`;
  }
  return error;
}
