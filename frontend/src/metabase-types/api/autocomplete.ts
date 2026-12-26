import type { CardId, CardType } from "./card";
import type { DatabaseId } from "./database";

export type AutocompleteRequest = {
  databaseId: DatabaseId;
  prefix?: string;
  substring?: string;
};

export type TableAutocompleteSuggestion = {
  type: "table";
  name: string;
};

export type FieldAutocompleteSuggestion = {
  type: "field";
  name: string;
  table_name: string;
  database_type: string;
};

export type AutocompleteSuggestion =
  | TableAutocompleteSuggestion
  | FieldAutocompleteSuggestion;

export type CardAutocompleteRequest = {
  databaseId: DatabaseId;
  query: string;
};

export type CardAutocompleteSuggestion = {
  id: CardId;
  name: string;
  type: CardType;
  collection_name: string | null;
};

export type CardColumnAutocompleteRequest = {
  databaseId: DatabaseId;
  cardIds: CardId[];
  prefix?: string;
  substring?: string;
};

export type CardColumnAutocompleteSuggestion = {
  name: string;
  card_name: string;
  database_type: string | null;
};
