import { match } from "ts-pattern";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import type { Dayjs } from "metabase/dayjs";
import { parseTimestampWithTimezone } from "metabase/transforms/utils";
import { getTimeFormatFromStyle } from "metabase/utils/formatting";
import { parseTimestamp } from "metabase/utils/time-dayjs";
import type {
  DataTestId,
  DataTestRowValue,
  DataTestRun,
  DataTestRunStatus,
  DataTestTable,
  DataTestType,
  TransformRun,
  TransformRunStatus,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { STORED_TEXT_ELLIPSIS, STORED_TEXT_MAX_LENGTH } from "./constants";

const TRANSFORM_RUN_STATUSES: Record<DataTestRunStatus, TransformRunStatus> = {
  started: "started",
  passed: "succeeded",
  failed: "failed",
  error: "failed",
  timeout: "timeout",
};

export function getTransformRunStatus(
  status: DataTestRunStatus,
): TransformRunStatus {
  return TRANSFORM_RUN_STATUSES[status];
}

export function getRunStatusInfo(
  run: Pick<DataTestRun, "status" | "end_time"> | null,
): Pick<TransformRun, "status" | "end_time" | "message"> | null {
  if (run == null) {
    return null;
  }
  return {
    status: getTransformRunStatus(run.status),
    end_time: run.end_time,
    message: null,
  };
}

export function getTableName(table: DataTestTable) {
  return table.schema ? `${table.schema}.${table.name}` : table.name;
}

export function formatDataTestRunStatus(status: DataTestRunStatus) {
  switch (status) {
    case "started":
      return t`In progress`;
    case "passed":
      return t`Passed`;
    case "failed":
      return t`Failed`;
    case "error":
      return t`Error`;
    case "timeout":
      return t`Timeout`;
  }
}

export function formatDataTestRunTime(
  time: string,
  systemTimezone: string | undefined,
) {
  const date = parseTimestampWithTimezone(time, systemTimezone);
  return date.isValid() ? date.format("lll") : time;
}

function getUtcOffsetLabel(date: Dayjs) {
  return `UTC${date.format("Z")}`;
}

function convertToInstanceTimezone(
  date: Dayjs,
  systemTimezone: string | undefined,
) {
  if (systemTimezone == null) {
    return { date, timezone: getUtcOffsetLabel(date) };
  }
  try {
    return { date: date.tz(systemTimezone), timezone: systemTimezone };
  } catch {
    return { date, timezone: getUtcOffsetLabel(date) };
  }
}

function formatWithSeconds(date: Dayjs) {
  const format = date.localeData().longDateFormat("lll");
  return date.format(getTimeFormatFromStyle(format, "seconds"));
}

export function formatDataTestNow(
  now: string,
  systemTimezone: string | undefined,
) {
  const parsed = parseTimestamp(now);
  if (!parsed.isValid()) {
    return { time: now, timezone: null };
  }
  const { date, timezone } = convertToInstanceTimezone(parsed, systemTimezone);
  const time =
    date.second() === 0 ? date.format("lll") : formatWithSeconds(date);
  return { time, timezone };
}

export function isFailedDataTestRunStatus(status: DataTestRunStatus) {
  return status === "failed" || status === "error" || status === "timeout";
}

export function getRunErrorMessage(error: unknown) {
  const fallback = t`Failed to run the test`;
  // only a typed API error (a refusal or a failed run) has a code; other errors can hold a raw exception or an HTML page
  const isTypedError =
    isObject(error) && isObject(error.data) && "error-code" in error.data;
  return isTypedError ? getErrorMessage(error, fallback) : fallback;
}

export function isMeteredDataTestType(testType: DataTestType) {
  return match(testType)
    .with("transform", () => true)
    .with("card", "segment", "action", "measure", () => false)
    .exhaustive();
}

export function getRunDataTestCacheKey(
  testType: DataTestType,
  testId: DataTestId,
) {
  return `run-${testType}-test-${testId}`;
}

export function getExpectationAnchor(expectationName: string) {
  return `expectation-${encodeURIComponent(expectationName.toWellFormed())}`;
}

export function formatValue(value: DataTestRowValue | undefined): string {
  if (value === undefined) {
    return "";
  }
  return typeof value === "string" && isAmbiguousText(value)
    ? quoteText(value)
    : String(value);
}

export function isShortenedText(value: DataTestRowValue | undefined) {
  return (
    typeof value === "string" &&
    value.length === STORED_TEXT_MAX_LENGTH &&
    value.endsWith(STORED_TEXT_ELLIPSIS)
  );
}

const INVISIBLE_CHARACTER = /\p{C}/u;
const INVISIBLE_CHARACTERS_AND_SEPARATORS = /[\p{C}\p{Z}]/gu;
const CHARACTERS_WITH_COMBINING_MARKS = /\P{M}\p{M}*/gu;
const NON_ASCII_CHARACTERS = /[^\x20-\x7e]/gu;

function isAmbiguousText(text: string) {
  const singleSpacedText = text.trim().replace(/\s+/g, " ");
  return (
    text === "" ||
    text === "null" ||
    text !== singleSpacedText ||
    INVISIBLE_CHARACTER.test(text) ||
    !isNormalizedText(text)
  );
}

function isNormalizedText(text: string) {
  return text === text.normalize("NFC");
}

function quoteText(text: string) {
  const quotedText = JSON.stringify(text).replace(
    INVISIBLE_CHARACTERS_AND_SEPARATORS,
    (character) => (character === " " ? character : escapeText(character)),
  );
  if (isNormalizedText(text)) {
    return quotedText;
  }
  const quotedTextWithEscapedMarks = quotedText.replace(
    CHARACTERS_WITH_COMBINING_MARKS,
    (characters) =>
      isNormalizedText(characters)
        ? characters
        : escapeNonAsciiText(characters),
  );
  return quotedTextWithEscapedMarks === quotedText
    ? escapeNonAsciiText(quotedText)
    : quotedTextWithEscapedMarks;
}

function escapeNonAsciiText(text: string) {
  return text.replace(NON_ASCII_CHARACTERS, escapeText);
}

function escapeText(text: string) {
  return text
    .split("")
    .map(
      (codeUnit) =>
        `\\u${codeUnit.charCodeAt(0).toString(16).padStart(4, "0")}`,
    )
    .join("");
}
