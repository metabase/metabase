import { ESCAPE_CHAR, QUOTE_CHAR, parseCsv } from "metabase/utils/csv";

const VALUE_SEPARATOR = ",";

export const hasOpenQuote = (text: string) =>
  text.trim() !== "" && parseCsv(text).length === 0;

export const parseValues = (text: string) => {
  const parsedValues = parseCsv(
    hasOpenQuote(text) ? `${text}${QUOTE_CHAR}` : text,
  );
  const values =
    parsedValues.length > 0
      ? parsedValues
      : text.split(VALUE_SEPARATOR).map((value) => value.trim());
  return values.filter((value) => value !== "");
};

/** Escapes `value` such that `parseValues` reads it back as that value. */
export const encodeValue = (value: string) => {
  const needsQuotes =
    value.includes(VALUE_SEPARATOR) || value.startsWith(QUOTE_CHAR);
  if (!needsQuotes) {
    return value;
  }
  const escaped = value
    .replaceAll(ESCAPE_CHAR, `${ESCAPE_CHAR}${ESCAPE_CHAR}`)
    .replaceAll(QUOTE_CHAR, `${ESCAPE_CHAR}${QUOTE_CHAR}`);
  return `${QUOTE_CHAR}${escaped}${QUOTE_CHAR}`;
};
