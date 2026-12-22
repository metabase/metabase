import type { DatasetQuery, FieldReference } from "./query";

/** How many values an operator takes: "range" is two, the start first; "multi" is one or more */
export type AskAiFiltersValueKind = "none" | "single" | "range" | "multi";

export type AskAiFiltersOperator = {
  operator: string;
  values: AskAiFiltersValueKind;
};

export type AskAiFiltersColumn = {
  column: FieldReference;
  /** May be empty for a date column: the endpoint offers its own date operators */
  operators: AskAiFiltersOperator[];
};

export type AskAiFiltersRequest = {
  prompt: string;
  query: DatasetQuery;
  /** The index of the stage that the filters go to; a negative index counts from the last stage */
  stage: number;
  columns: AskAiFiltersColumn[];
};

export type AskAiFiltersResponse = {
  /** MBQL 5 filter clauses, joined by AND: one per part of a top-level AND, and one clause for an OR group */
  filters: unknown[];
};
