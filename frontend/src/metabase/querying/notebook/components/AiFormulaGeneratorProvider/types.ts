import type { GenerateCustomExpressionRequest } from "metabase-types/api";

export type AiFormulaGeneratorAccess = "loading" | "available" | "unavailable";

export type AiFormulaRequest = Omit<
  GenerateCustomExpressionRequest,
  "metabot_id"
>;

export type AiFormulaResult =
  | { status: "generated"; expression: string; name?: string }
  | { status: "error"; message: string }
  | { status: "cancelled" };

export type AiFormulaGenerator = {
  access: AiFormulaGeneratorAccess;
  /** Resolves to `cancelled` when `signal` aborts the request. */
  generate: (
    request: AiFormulaRequest,
    signal: AbortSignal,
  ) => Promise<AiFormulaResult>;
};
