import type {
  CardAutocompleteSuggestion,
  CardColumnAutocompleteSuggestion,
  FieldAutocompleteSuggestion,
  TableAutocompleteSuggestion,
} from "metabase-types/api";

export const createMockTableAutocompleteSuggestion = (
  opts?: Partial<TableAutocompleteSuggestion>,
): TableAutocompleteSuggestion => ({
  type: "table",
  name: "ORDERS",
  ...opts,
});

export const createMockFieldAutocompleteSuggestion = (
  opts?: Partial<FieldAutocompleteSuggestion>,
): FieldAutocompleteSuggestion => ({
  type: "field",
  name: "ID",
  table_name: "ORDERS",
  database_type: "INTEGER",
  ...opts,
});

export const createMockCardAutocompleteSuggestion = (
  opts?: Partial<CardAutocompleteSuggestion>,
): CardAutocompleteSuggestion => ({
  id: 1,
  name: "Question",
  type: "question",
  collection_name: null,
  ...opts,
});

export const createMockCardColumnAutocompleteSuggestion = (
  opts?: Partial<CardColumnAutocompleteSuggestion>,
): CardColumnAutocompleteSuggestion => ({
  name: "ID",
  card_name: "Question",
  database_type: "INTEGER",
  ...opts,
});
