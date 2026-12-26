import type { CardId } from "./card";
import type { DatabaseId } from "./database";

export type AutocompleteSuggestion = {
  id?: CardId; // only for cards
  name: string;
  detail: string;
};

export type AutocompleteRequest = {
  databaseId: DatabaseId;
  prefix?: string;
  substring?: string;
};

export type CardAutocompleteRequest = {
  databaseId: DatabaseId;
  query: string;
};

export type CardColumnAutocompleteRequest = {
  databaseId: DatabaseId;
  cardIds: CardId[];
  prefix?: string;
  substring?: string;
};
