import { QUOTE_CHAR, parseCsv } from "metabase/utils/csv";

export const hasOpenQuote = (text: string) =>
  text.trim() !== "" && parseCsv(text).length === 0;

export const parseValues = (text: string) => {
  const parsedValues = parseCsv(
    hasOpenQuote(text) ? `${text}${QUOTE_CHAR}` : text,
  );
  const values =
    parsedValues.length > 0
      ? parsedValues
      : text.split(",").map((value) => value.trim());
  return values.filter((value) => value !== "");
};
