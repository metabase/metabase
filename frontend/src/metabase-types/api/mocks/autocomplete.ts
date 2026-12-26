import type {
  CardAutocompleteSuggestion,
  CardColumnAutocompleteSuggestion,
  FieldAutocompleteSuggestion,
  TableAutocompleteSuggestion,
} from "metabase-types/api";

export const createMockTableAutocompleteSuggestion = ({
  name = "ORDERS",
  quoted_name = `"${name}"`,
  ...opts
}: Partial<TableAutocompleteSuggestion> = {}): TableAutocompleteSuggestion => ({
  type: "table",
  name,
  quoted_name,
  ...opts,
});

export const createMockFieldAutocompleteSuggestion = ({
  name = "ID",
  quoted_name = `"${name}"`,
  ...opts
}: Partial<FieldAutocompleteSuggestion> = {}): FieldAutocompleteSuggestion => ({
  type: "field",
  name,
  quoted_name,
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

export const createMockCardColumnAutocompleteSuggestion = ({
  name = "ID",
  quoted_name = `"${name}"`,
  ...opts
}: Partial<CardColumnAutocompleteSuggestion> = {}): CardColumnAutocompleteSuggestion => ({
  name,
  quoted_name,
  card_name: "Question",
  database_type: "INTEGER",
  ...opts,
});
