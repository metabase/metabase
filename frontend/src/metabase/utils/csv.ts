import { parse } from "csv-parse/browser/esm/sync";

export const DELIMITERS = [",", "\t", "\n"];
export const QUOTE_CHAR = '"';
export const ESCAPE_CHAR = "\\";

export const parseCsv = (rawValue: string): string[] => {
  try {
    return parse(rawValue, {
      delimiter: DELIMITERS,
      skip_empty_lines: true,
      relax_column_count: true,
      relax_quotes: true,
      trim: true,
      quote: QUOTE_CHAR,
      escape: ESCAPE_CHAR,
    }).flat();
  } catch (err) {
    return [];
  }
};
