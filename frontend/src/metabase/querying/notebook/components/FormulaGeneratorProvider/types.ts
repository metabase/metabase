import type { GenerateCustomExpressionRequest } from "metabase-types/api";

export type FormulaGeneratorAccess = "loading" | "available" | "unavailable";

export type FormulaGenerationRequest = Omit<
  GenerateCustomExpressionRequest,
  "metabot_id"
>;

export type FormulaGenerationResult =
  | { status: "generated"; expression: string; name?: string }
  | { status: "error"; message: string }
  | { status: "cancelled" };

/** Generates formulas with AI for the notebook's expression editors. */
export type FormulaGenerator = {
  access: FormulaGeneratorAccess;
  /** Resolves to `cancelled` when `signal` aborts the request. */
  generate: (
    request: FormulaGenerationRequest,
    signal: AbortSignal,
  ) => Promise<FormulaGenerationResult>;
};
