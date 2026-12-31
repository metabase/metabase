import type { PillContent } from "../types";

import type { BoolOp } from "./tree";

export type PillToken<F> = { type: "pill"; filter: F; content: PillContent };

export type AndToken = { type: "and" };
export type OrToken = { type: "or" };
export type OpenToken = { type: "open" };
export type CloseToken = { type: "close" };

export type Token<F> =
  | PillToken<F>
  | AndToken
  | OrToken
  | OpenToken
  | CloseToken;

export type TokenType = Token<unknown>["type"];

// The tokens of each tree, by tree index.
export type TokensByTree<F> = Token<F>[][];

export type BoolOpToken = AndToken | OrToken;
export type ParenToken = OpenToken | CloseToken;
export type ConnectorToken = BoolOpToken | ParenToken;

export const isPillToken = <F>(
  token: Token<F> | undefined,
): token is PillToken<F> => token?.type === "pill";

export const getPillFilters = <F>(tokens: readonly Token<F>[]): F[] =>
  tokens.filter(isPillToken).map((token) => token.filter);

export const isAndToken = <F>(token: Token<F> | undefined): token is AndToken =>
  token?.type === "and";

export const isOrToken = <F>(token: Token<F> | undefined): token is OrToken =>
  token?.type === "or";

export const isOpenToken = <F>(
  token: Token<F> | undefined,
): token is OpenToken => token?.type === "open";

export const isCloseToken = <F>(
  token: Token<F> | undefined,
): token is CloseToken => token?.type === "close";

export const isBoolOpToken = <F>(
  token: Token<F> | undefined,
): token is BoolOpToken => isAndToken(token) || isOrToken(token);

export const isConnectorToken = <F>(
  token: Token<F> | undefined,
): token is ConnectorToken =>
  isBoolOpToken(token) || isOpenToken(token) || isCloseToken(token);

export const pillToken = <F>(
  filter: F,
  content: PillContent,
): PillToken<F> => ({
  type: "pill",
  filter,
  content,
});

export const boolOpToken = (type: BoolOp): BoolOpToken => ({ type });

export const openToken = (): OpenToken => ({ type: "open" });

export const closeToken = (): CloseToken => ({ type: "close" });

const isSameToken = <F>(token: Token<F>, other: Token<F>) =>
  isPillToken(token)
    ? isPillToken(other) && token.filter === other.filter
    : token.type === other.type;

export const dropTrailingEmptyTrees = <F>(tokensByTree: TokensByTree<F>) =>
  tokensByTree.slice(
    0,
    tokensByTree.findLastIndex((tokens) => tokens.length > 0) + 1,
  );

export const isSameTokensByTree = <F>(
  tokensByTree: TokensByTree<F>,
  other: TokensByTree<F>,
) => {
  const left = dropTrailingEmptyTrees(tokensByTree);
  const right = dropTrailingEmptyTrees(other);
  return (
    left.length === right.length &&
    left.every(
      (tokens, treeIndex) =>
        tokens.length === right[treeIndex].length &&
        tokens.every((token, index) =>
          isSameToken(token, right[treeIndex][index]),
        ),
    )
  );
};

export const hasOr = <F>(tokens: readonly Token<F>[]) => tokens.some(isOrToken);

export const BOOL_OP_TEXT: Record<BoolOpToken["type"], string> = {
  and: "and",
  or: "or",
};

export const PAREN_TEXT: Record<ParenToken["type"], string> = {
  open: "(",
  close: ")",
};

const startsOperand = <F>(token: Token<F>) =>
  isPillToken(token) || isOpenToken(token);

const endsOperand = <F>(token: Token<F> | undefined) =>
  isPillToken(token) || isCloseToken(token);

const writeOutAnds = <F>(tokens: readonly Token<F>[]): Token<F>[] =>
  tokens.flatMap((token, index) =>
    startsOperand(token) && endsOperand(tokens[index - 1])
      ? [boolOpToken("and"), token]
      : [token],
  );

// Product doc: pills side by side are AND-ed, and the AND stays hidden until
// there is an OR; then all ANDs show. Trees can't share an OR, so each tree
// decides on its own.
export const applyImplicitAnds = <F>(
  tokensByTree: TokensByTree<F>,
): TokensByTree<F> =>
  tokensByTree.map((tokens) =>
    hasOr(tokens)
      ? writeOutAnds(tokens)
      : tokens.filter((token) => !isAndToken(token)),
  );
