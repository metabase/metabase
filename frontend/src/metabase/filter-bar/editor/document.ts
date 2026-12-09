import {
  type Editor,
  type JSONContent,
  type Range,
  findChildren,
} from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { TextSelection, type Transaction } from "@tiptap/pm/state";
import type { NodeViewProps } from "@tiptap/react";
import { P, match } from "ts-pattern";

import {
  type PillToken,
  type Token,
  type TokensByTree,
  applyImplicitAnds,
  isConnectorToken,
  isPillToken,
  isSameTokensByTree,
  join,
  normalizeTokens,
} from "../model";

import {
  connectorContent,
  getConnectorToken,
  getEditedPill,
  getPillToken,
  pillContent,
  thenContent,
} from "./nodes/nodes";
import {
  isConnectorNode,
  isDraftNode,
  isPillNode,
  isThenNode,
} from "./nodes/types";
type DocumentToken<F> = { token: Token<F>; pos: number };

const tokenToNode = <F>(token: Token<F>): JSONContent =>
  match(token)
    .with(P.when(isPillToken), pillContent)
    .with(P.when(isConnectorToken), connectorContent)
    .exhaustive();

export const tokensToContent = <F>(
  tokensByTree: TokensByTree<F>,
): JSONContent => ({
  type: "doc",
  content: join(
    tokensByTree.map((tokens) => tokens.map(tokenToNode)),
    thenContent,
  ),
});

const nodeToToken = <F>(node: PmNode): Token<F> | null =>
  match(node)
    .with(P.when(isPillNode), () => getPillToken<F>(node))
    .with(P.when(isDraftNode), () => getEditedPill<F>(node))
    .with(P.when(isConnectorNode), () => getConnectorToken(node))
    .otherwise(() => null);

export const documentToTokensWithPositions = <F>(
  doc: PmNode,
): DocumentToken<F>[][] => {
  const tokensByTree: DocumentToken<F>[][] = [[]];
  doc.descendants((node, pos) => {
    const token = nodeToToken<F>(node);
    if (isThenNode(node)) {
      tokensByTree.push([]);
    } else if (token) {
      tokensByTree.at(-1)?.push({ token, pos });
    }
  });
  return tokensByTree;
};

export const documentToTokens = <F>(doc: PmNode): TokensByTree<F> =>
  documentToTokensWithPositions<F>(doc).map((items) =>
    items.map(({ token }) => token),
  );

export const getTreeIndexAt = (doc: PmNode, pos: number) =>
  findChildren(doc, isThenNode).filter((then) => then.pos < pos).length;

export const getNodeViewTreeIndex = ({
  editor,
  getPos,
}: Pick<NodeViewProps, "editor" | "getPos">) =>
  getTreeIndexAt(editor.state.doc, getPos() ?? 0);

const findTreeEnd = (doc: PmNode, treeIndex: number) => {
  const thens = findChildren(doc, isThenNode);
  const next = thens.at(treeIndex);
  return next
    ? { pos: next.pos, missingThens: 0 }
    : { pos: doc.content.size, missingThens: treeIndex - thens.length };
};

export const insertAtTree = (
  transaction: Transaction,
  range: Range,
  node: PmNode,
  targetTree: number,
) => {
  transaction.delete(range.from, range.to);
  const isCaretTree =
    getTreeIndexAt(transaction.doc, range.from) === targetTree;
  const target = isCaretTree
    ? { pos: range.from, missingThens: 0 }
    : findTreeEnd(transaction.doc, targetTree);
  const { schema } = transaction.doc.type;
  const thens = Array.from({ length: target.missingThens }, () =>
    schema.nodeFromJSON(thenContent()),
  );
  transaction.insert(target.pos, [...thens, node]);
  return target.pos + thens.reduce((size, then) => size + then.nodeSize, 0);
};

export const placePill = <F>(
  editor: Editor,
  range: Range,
  token: PillToken<F>,
  targetTree: number,
) => {
  const { state } = editor;
  const pill = state.schema.nodeFromJSON(pillContent(token));
  const transaction = state.tr;
  const pos = insertAtTree(transaction, range, pill, targetTree);
  editor.view.dispatch(
    transaction.setSelection(
      TextSelection.create(transaction.doc, pos + pill.nodeSize),
    ),
  );
  return true;
};

export const readTokens = <F>(editor: Editor) =>
  applyImplicitAnds(documentToTokens<F>(editor.state.doc));

export const replaceDocument = <F>(
  editor: Editor,
  tokens: TokensByTree<F>,
  { emitUpdate = true }: { emitUpdate?: boolean } = {},
) => {
  editor.commands.setContent(tokensToContent(tokens), {
    emitUpdate,
  });
};

const hasLooseContent = (doc: PmNode) =>
  findChildren(doc, (node) => node.isText || isDraftNode(node)).length > 0;

export const normalizeDocument = <F>(editor: Editor) => {
  const tokens = documentToTokens<F>(editor.state.doc);
  const normalized = normalizeTokens(tokens);
  const isNormalized =
    isSameTokensByTree(normalized, tokens) &&
    !hasLooseContent(editor.state.doc);
  if (!isNormalized) {
    replaceDocument(editor, normalized);
  }
};

const getRangeRect = (editor: Editor, range: Range) => {
  const dom = editor.view.nodeDOM(range.from);
  if (dom instanceof Element && range.to > range.from) {
    return dom.getBoundingClientRect();
  }
  const { top, bottom, left } = editor.view.coordsAtPos(range.from);
  return new DOMRect(left, top, 0, bottom - top);
};

const getPillRangeAt = (editor: Editor, pos: number): Range => {
  const node = editor.state.doc.nodeAt(pos);
  return { from: pos, to: isPillNode(node) ? pos + node.nodeSize : pos };
};

export const getPillRectAt = (editor: Editor, pos: number) =>
  getRangeRect(editor, getPillRangeAt(editor, pos));

export const placePillAt = <F>(
  editor: Editor,
  pos: number,
  token: PillToken<F>,
  targetTree: number,
) => placePill(editor, getPillRangeAt(editor, pos), token, targetTree);
