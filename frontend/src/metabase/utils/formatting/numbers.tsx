/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-member-access, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import type { ReactNode } from "react";

import {
  type NumberValue,
  compareNumberValues,
  multiplyDecimalString,
} from "metabase/utils/number";
import type {
  CurrencyPosition,
  DurationStyle,
  DurationUnit,
} from "metabase-types/api";
import { isDecimalString } from "metabase-types/guards";

import { COMPACT_CURRENCY_OPTIONS, getCurrencySymbol } from "./currency";
import { formatDuration } from "./duration";

const DISPLAY_COMPACT_DECIMALS_CUTOFF = 1000;

const FIXED_NUMBER_FORMATTER = new Intl.NumberFormat("en", {
  useGrouping: true,
  minimumFractionDigits: 0,
  maximumFractionDigits: 0,
});

const PRECISION_NUMBER_FORMATTER = new Intl.NumberFormat("en", {
  minimumFractionDigits: 0,
  maximumFractionDigits: 2,
});

export type FormatNumberOptions = {
  _numberFormatter?: Intl.NumberFormat;
  compact?: boolean;
  currency?: string;
  currency_in_header?: boolean;
  currency_position?: CurrencyPosition;
  currency_style?: string;
  decimals?: string | number;
  duration_precision?: DurationUnit;
  duration_style?: DurationStyle;
  duration_unit?: DurationUnit;
  maximumFractionDigits?: number;
  minimumFractionDigits?: number;
  minimumIntegerDigits?: number;
  maximumSignificantDigits?: number;
  minimumSignificantDigits?: number;
  negativeInParentheses?: boolean;
  number_separators?: string;
  number_style?: string;
  scale?: number;
  type?: string;
};

type FormatNumberJsxOptions = FormatNumberOptions & {
  jsx?: boolean;
};

type DefaultFormatNumberOptions = {
  compact: boolean;
  maximumFractionDigits: number;
  minimumFractionDigits?: number;
};

const DEFAULT_NUMBER_OPTIONS: DefaultFormatNumberOptions = {
  compact: false,
  maximumFractionDigits: 2,
};

// for extracting number portion from a formatted currency string
//
// NOTE: match minus/plus and number separately to handle interposed currency symbol -$1.23
const NUMBER_REGEX = /([+\-])?[^0-9]*([0-9., ]+)/;

const DEFAULT_NUMBER_SEPARATORS = ".,";

function getDefaultNumberOptions(options: { decimals?: string | number }) {
  const defaults = { ...DEFAULT_NUMBER_OPTIONS };

  // decimals sets the exact number of digits after the decimal place
  if (typeof options.decimals === "number" && !isNaN(options.decimals)) {
    defaults.minimumFractionDigits = options.decimals;
    defaults.maximumFractionDigits = options.decimals;
  }

  return defaults;
}

function formatWithIntl(
  formatter: Intl.NumberFormat,
  value: NumberValue,
): string {
  // ECMA-402 Intl.NumberFormat#format accepts decimal numeric strings natively
  return formatter.format(value as number | bigint);
}

function formatToPartsWithIntl(
  formatter: Intl.NumberFormat,
  value: NumberValue,
): Intl.NumberFormatPart[] {
  // ECMA-402 Intl.NumberFormat#formatToParts accepts decimal numeric strings natively
  return formatter.formatToParts(value as number | bigint);
}

export function formatNumber(
  number: NumberValue,
  options?: FormatNumberOptions,
): string;
export function formatNumber(
  number: NumberValue,
  options: FormatNumberJsxOptions = {},
): string | ReactNode {
  options = {
    ...getDefaultNumberOptions(options),
    ...options,
  };

  if (typeof options.scale === "number" && !isNaN(options.scale)) {
    number = multiply(number, options.scale);
  }

  if (isNegative(number) && options.negativeInParentheses) {
    return (
      "(" +
      formatNumber(negate(number), {
        ...options,
        negativeInParentheses: false,
      }) +
      ")"
    );
  }

  if (options.number_style === "duration") {
    return formatDuration(Number(number), options);
  }

  if (options.compact) {
    return formatNumberCompact(number, options);
  } else if (options.number_style === "scientific") {
    return formatNumberScientific(number, options);
  } else {
    try {
      let nf;
      if (
        compareNumberValues(abs(number), 1) < 0 &&
        options.decimals == null &&
        options.number_style !== "percent"
      ) {
        // NOTE: special case to match existing behavior for small numbers, use
        // max significant digits instead of max fraction digits
        nf = numberFormatterForOptions({
          ...options,
          maximumSignificantDigits: Math.max(
            2,
            options.minimumSignificantDigits || 0,
          ),
          maximumFractionDigits: undefined,
        });
      } else if (options._numberFormatter) {
        // NOTE: options._numberFormatter allows you to provide a predefined
        // Intl.NumberFormat object for increased performance
        nf = options._numberFormatter;
      } else {
        nf = numberFormatterForOptions(options);
      }

      const currencyAfterAmount =
        options.number_style === "currency" &&
        options.currency_position === "after" &&
        options.currency_style !== "name";
      let formatted = currencyAfterAmount
        ? formatCurrencyAfterAmount(nf, number)
        : formatWithIntl(nf, number);

      // extract number portion of currency if we're formatting a cell
      if (
        options["type"] === "cell" &&
        options["currency_in_header"] &&
        options["number_style"] === "currency"
      ) {
        const match = formatted.match(NUMBER_REGEX);
        if (match) {
          formatted = (match[1] || "").trim() + (match[2] || "").trim();
        }
      }

      // replace the separators if not default
      const separators = options["number_separators"];
      if (separators && separators !== DEFAULT_NUMBER_SEPARATORS) {
        formatted = replaceNumberSeparators(formatted, separators);
      }

      // fixes issue where certain symbols, such as
      // czech Kč, and Bitcoin ₿, are not displayed
      if (options["currency"] && options["currency_style"] === "symbol") {
        formatted = formatted.replace(
          options["currency"],
          getCurrencySymbol(options["currency"]),
        );
      }

      return formatted;
    } catch (e) {
      console.warn("Error formatting number", e);
      // fall back to old, less capable formatter
      // NOTE: does not handle things like currency, percent
      return formatWithIntl(FIXED_NUMBER_FORMATTER, number);
    }
  }
}

function formatCurrencyAfterAmount(
  formatter: Intl.NumberFormat,
  value: NumberValue,
): string {
  const parts = formatToPartsWithIntl(formatter, value);
  const currency = parts.find((part) => part.type === "currency");
  if (!currency) {
    return formatWithIntl(formatter, value);
  }

  const amount = parts
    .filter((part) => part.type !== "currency" && part.type !== "literal")
    .map((part) => part.value)
    .join("");

  return `${amount}\u00a0${currency.value}`;
}

export function formatChangeWithSign(
  change: number,
  { maximumFractionDigits = 2 } = {},
): string {
  if (change === Infinity) {
    return "+∞%";
  }

  const formattedNumber = formatNumber(change, {
    number_style: "percent",
    maximumFractionDigits,
  });

  return change > 0 ? `+${formattedNumber}` : formattedNumber;
}

export const formatPercent = (percent: number) =>
  `${(100 * percent).toFixed(Math.abs(percent) === 1 ? 0 : 2)} %`;

const INTL_NUMBER_STYLES = ["decimal", "percent", "currency"] as const;

function getIntlNumberStyle(
  numberStyle: string | undefined,
): Intl.NumberFormatOptions["style"] {
  return INTL_NUMBER_STYLES.find((style) => style === numberStyle);
}

const NUMBER_FORMATTER_CACHE_SIZE = 100;
const numberFormatterCache = new Map<string, Intl.NumberFormat>();

export function numberFormatterForOptions(options: FormatNumberOptions) {
  options = {
    ...getDefaultNumberOptions(options),
    ...options,
  };
  const formatterOptions: Intl.NumberFormatOptions = {
    style: getIntlNumberStyle(options.number_style),
    currency: options.currency,
    currencyDisplay:
      // Unjustified type cast. FIXME
      options.currency_style as Intl.NumberFormatOptions["currencyDisplay"],
    // always use grouping separators, but we may replace/remove them depending on number_separators option
    useGrouping: true,
    minimumIntegerDigits: options.minimumIntegerDigits,
    minimumFractionDigits: options.minimumFractionDigits,
    maximumFractionDigits: options.maximumFractionDigits,
    minimumSignificantDigits: options.minimumSignificantDigits,
    maximumSignificantDigits: options.maximumSignificantDigits,
  };
  const cacheKey = JSON.stringify(formatterOptions);
  const cached = numberFormatterCache.get(cacheKey);
  if (cached) {
    return cached;
  }
  // always use "en" locale so we have known number separators we can replace depending on number_separators option
  // TODO: if we do that how can we get localized currency names?
  const formatter = new Intl.NumberFormat("en", formatterOptions);
  if (numberFormatterCache.size >= NUMBER_FORMATTER_CACHE_SIZE) {
    const oldestKey = numberFormatterCache.keys().next().value;
    if (oldestKey !== undefined) {
      numberFormatterCache.delete(oldestKey);
    }
  }
  numberFormatterCache.set(cacheKey, formatter);
  return formatter;
}

function formatNumberCompact(
  value: NumberValue,
  options: FormatNumberJsxOptions,
): string | ReactNode {
  if (options.number_style === "percent") {
    return _formatNumberCompact(multiply(value, 100), options) + "%";
  }
  if (options.number_style === "currency") {
    try {
      const nf = numberFormatterForOptions({
        ...options,
        ...COMPACT_CURRENCY_OPTIONS,
      });
      const currencyPosition = options.currency_position ?? "before";

      if (
        compareNumberValues(abs(value), DISPLAY_COMPACT_DECIMALS_CUTOFF) < 0
      ) {
        return currencyPosition === "after"
          ? formatCurrencyAfterAmount(nf, value)
          : formatWithIntl(nf, value);
      }
      const { value: currency } = formatToPartsWithIntl(nf, value).find(
        (part) => part.type === "currency",
      ) ?? { value: "" };

      const valueSign = isNegative(value) ? "-" : "";
      const amount = _formatNumberCompact(abs(value), options);

      return currencyPosition === "after"
        ? `${valueSign}${amount}\u00a0${currency}`
        : valueSign + currency + amount;
    } catch (e) {
      // Intl.NumberFormat failed, so we fall back to a non-currency number
      return _formatNumberCompact(value, options);
    }
  }
  if (options.number_style === "scientific") {
    return formatNumberScientific(value, {
      ...options,
      // unsetting maximumFractionDigits prevents truncation of small numbers
      maximumFractionDigits: undefined,
      minimumFractionDigits: 1,
    });
  }
  return _formatNumberCompact(value, options);
}

function _formatNumberCompact(
  value: NumberValue,
  options: FormatNumberOptions = {},
): string {
  if (compareNumberValues(value, 0) === 0) {
    // 0 => 0
    return "0";
  }

  let formatted;
  if (compareNumberValues(abs(value), DISPLAY_COMPACT_DECIMALS_CUTOFF) < 0) {
    // 0.1 => 0.1
    formatted = formatWithIntl(PRECISION_NUMBER_FORMATTER, value);

    // round the number if decimals is set and the result is more compact
    if (options.decimals != null && typeof value === "number") {
      const rounded = String(roundFloat(value, +options.decimals));
      if (String(rounded).length < String(formatted).length) {
        formatted = String(rounded);
      }
    }
  } else if (typeof value === "number") {
    const isDefaultDecimalCount =
      options.maximumFractionDigits ===
      DEFAULT_NUMBER_OPTIONS.maximumFractionDigits;

    let decimals: number | null =
      typeof options.decimals === "number" && isFinite(options.decimals)
        ? options.decimals
        : null;

    if (decimals == null) {
      decimals =
        options.maximumFractionDigits == null || isDefaultDecimalCount
          ? 1
          : options.maximumFractionDigits;
    }

    formatted = compactNumber(value, decimals);
  } else {
    formatted = formatWithIntl(PRECISION_NUMBER_FORMATTER, value);
  }

  return options?.number_separators !== DEFAULT_NUMBER_SEPARATORS
    ? replaceNumberSeparators(formatted, options?.number_separators)
    : formatted;
}

// replaces the decimal and grouping separators with those specified by a NumberSeparators option
function replaceNumberSeparators(formatted: any, separators: any) {
  const [decimalSeparator, groupingSeparator] = (separators || ".,").split("");

  const separatorMap = {
    ",": groupingSeparator || "",
    ".": decimalSeparator,
  };

  return formatted.replace(
    /[,.]/g,
    (separator: "." | ",") => separatorMap[separator],
  );
}

function formatNumberScientific(
  value: NumberValue,
  options: FormatNumberJsxOptions,
): string | ReactNode {
  if (typeof value === "bigint" || typeof value === "string") {
    value = Number(value);
  }

  const exp = replaceNumberSeparators(
    value.toExponential(options.minimumFractionDigits),
    options?.number_separators,
  );
  if (options.jsx) {
    const [m, n] = exp.split("e");
    return (
      <span>
        {/* eslint-disable-next-line i18next/no-literal-string */}
        {m}×10<sup>{n.replace(/^\+/, "")}</sup>
      </span>
    );
  } else {
    return exp;
  }
}

/**
 * Rounds a floating-point number to the specified number of decimal places.
 */
export function roundFloat(
  value: number,
  decimalPlaces: number = DEFAULT_NUMBER_OPTIONS.maximumFractionDigits,
): number {
  const factor = Math.pow(10, decimalPlaces);

  return Math.round(value * factor) / factor;
}

function isNegative(a: NumberValue): boolean {
  return compareNumberValues(a, 0) < 0;
}

function negate(a: NumberValue): NumberValue {
  if (typeof a === "string") {
    const negated = a.startsWith("-") ? a.slice(1) : `-${a}`;
    return isDecimalString(negated) ? negated : Number(negated);
  }
  return -a;
}

function abs(a: NumberValue): NumberValue {
  return isNegative(a) ? negate(a) : a;
}

/**
 * Multiplies two numbers, handling bigints, exact decimal strings, and floats safely.
 */
function multiply(a: NumberValue, b: number): NumberValue {
  if (typeof a === "string") {
    return multiplyDecimalString(a, b);
  } else if (typeof a === "bigint" && Number.isInteger(b)) {
    return a * BigInt(b);
  } else {
    return Number(a) * b;
  }
}

function compactNumber(value: number, decimals: number): string {
  const numberFormat = new Intl.NumberFormat("en", {
    notation: "compact",
    useGrouping: false,
    maximumFractionDigits: decimals,
    minimumFractionDigits: decimals,
  });
  let formatted = numberFormat.format(value);
  // Match legacy casing for thousands
  if (formatted.endsWith("K")) {
    formatted = formatted.replace("K", "k");
  }
  return formatted;
}
