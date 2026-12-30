import type { DatabaseId } from "./database";

export type GenerateCustomExpressionReference = {
  name: string;
  type?: string | null;
};

export type GenerateCustomExpressionRequest = {
  mode: "aggregation" | "expression" | "filter";
  prompt: string;
  columns: GenerateCustomExpressionReference[];
  metrics?: GenerateCustomExpressionReference[] | null;
  measures?: GenerateCustomExpressionReference[] | null;
  table_name?: string | null;
  source?: string | null;
  database_id: DatabaseId;
};

export type GenerateCustomExpressionResponse = {
  expression: string;
  name: string;
};
