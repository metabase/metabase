import type { Card, CardId } from "./card";
import type { DatabaseId } from "./database";
import type { Field } from "./field";
import type { Table } from "./table";

export type AutocompleteRequest = {
  databaseId: DatabaseId;
  prefix?: string;
  substring?: string;
};

export type TableAutocompleteSuggestion = Pick<Table, "name">;

export type FieldAutocompleteSuggestion = Pick<
  Field,
  "name" | "database_type" | "semantic_type"
> & {
  table_name: Table["name"];
};

export type AutocompleteSuggestion =
  | TableAutocompleteSuggestion
  | FieldAutocompleteSuggestion;

export type CardAutocompleteRequest = {
  databaseId: DatabaseId;
  query: string;
};

export type CardAutocompleteSuggestion = Pick<Card, "id" | "name" | "type"> & {
  collection_name: string | null;
};

export type CardColumnAutocompleteRequest = {
  databaseId: DatabaseId;
  cardIds: CardId[];
  prefix?: string;
  substring?: string;
};

export type CardColumnAutocompleteSuggestion = Pick<Field, "name"> & {
  database_type: Field["database_type"] | null;
  card_name: Card["name"];
};
