import { t } from "ttag";

import type { Node } from "./pratt";

/** What is wrong with an expression, which gives the title of the error. */
export type ExpressionErrorKind =
  | "syntax"
  | "type"
  | "column"
  | "function"
  | "unsupported"
  | "arguments"
  | "reference";

/*
 * This class helps anything that handles parser errors to use instanceof to
 * easily distinguish between compilation error exceptions and exceptions due to
 * bugs
 */
export abstract class ExpressionError extends Error {
  kind: ExpressionErrorKind = "syntax";
  abstract get pos(): number | null;
  abstract get len(): number | null;
  abstract get friendly(): boolean;
}

export class CompileError extends ExpressionError {
  constructor(
    message: string,
    private node?: Node,
    kind: ExpressionErrorKind = "syntax",
  ) {
    super(message);
    this.kind = kind;
  }

  get friendly(): boolean {
    return true;
  }

  get pos(): number | null {
    return this.node?.token?.start ?? null;
  }

  get len(): number | null {
    return this.node?.token?.length ?? null;
  }
}

export class DiagnosticError extends ExpressionError {
  pos: number | null;
  len: number | null;
  friendly: boolean;

  constructor(
    message: string,
    {
      pos = null,
      len = null,
      friendly = true,
      kind = "syntax",
    }: {
      pos?: number | null;
      len?: number | null;
      friendly?: boolean;
      kind?: ExpressionErrorKind;
    } = {},
  ) {
    super(message);
    this.kind = kind;
    this.pos = pos;
    this.len = len;
    this.friendly = friendly;
  }
}

export class UnsupportedFunctionError extends DiagnosticError {}

export function isExpressionError(err: unknown): err is ExpressionError {
  return err !== null && err instanceof ExpressionError;
}

export function renderError(error: unknown): ExpressionError {
  if (isExpressionError(error) && error.friendly) {
    return error;
  }
  return new DiagnosticError(
    t`This expression can't be read. Check it for typos, or for missing brackets or commas.`,
  );
}
