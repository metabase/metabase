import {
  type Editor,
  type JSONContent,
  type Range,
  findChildren,
} from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import {
  type EditorState,
  TextSelection,
  type Transaction,
} from "@tiptap/pm/state";
import type { NodeViewProps } from "@tiptap/react";
import { P, match } from "ts-pattern";

import {
  type PillToken,
  type Token,
  type TokensByTree,
  applyImplicitAnds,
  dropTrailingEmptyTrees,
  isConnectorToken,
  isPillToken,
  isSameTokensByTree,
  join,
  normalizeTokens,
  tokensToTrees,
} from "../model";
import type { FilterTree } from "../types";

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
import {
  DOCUMENT_REPLACED_META,
  getExternalEditorTarget,
} from "./plugins/external-editor-target";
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
    dropTrailingEmptyTrees(tokensByTree).map((tokens) =>
      tokens.map(tokenToNode),
    ),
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

export const getOriginTreeIndex = (doc: PmNode, range: Range) => {
  const value: unknown = doc.nodeAt(range.from)?.attrs.originTreeIndex;
  return typeof value === "number" ? value : getTreeIndexAt(doc, range.from);
};

/** The range of the tree at `pos`, between the `then`s around it */
export const getTreeRangeAt = (doc: PmNode, pos: number): Range => {
  const thens = findChildren(doc, isThenNode);
  const before = thens.findLast((then) => then.pos < pos);
  const after = thens.find((then) => then.pos >= pos);
  return {
    from: before ? before.pos + before.node.nodeSize : 0,
    to: after?.pos ?? doc.content.size,
  };
};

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

/** Puts the pill in its tree in place of `range`. Returns the position after it */
export const insertPill = <F>(
  transaction: Transaction,
  range: Range,
  token: PillToken<F>,
  targetTree: number,
) => {
  const pill = transaction.doc.type.schema.nodeFromJSON(pillContent(token));
  return insertAtTree(transaction, range, pill, targetTree) + pill.nodeSize;
};

export const placeNode = (
  editor: Editor,
  range: Range,
  node: PmNode,
  nodeTreeIndex: number,
  caretOffset = node.nodeSize,
  caretTreeIndex = nodeTreeIndex,
) => {
  const { tr } = editor.state;
  const pos = insertAtTree(tr, range, node, nodeTreeIndex);
  const caret =
    caretTreeIndex === nodeTreeIndex
      ? pos + caretOffset
      : findTreeEnd(tr.doc, caretTreeIndex).pos;
  editor.view.dispatch(tr.setSelection(TextSelection.create(tr.doc, caret)));
  return true;
};

export const placePill = <F>(
  editor: Editor,
  range: Range,
  token: PillToken<F>,
  targetTree: number,
) => {
  const { doc, schema } = editor.state;
  const node = schema.nodeFromJSON(pillContent(token));
  return placeNode(
    editor,
    range,
    node,
    targetTree,
    node.nodeSize,
    getOriginTreeIndex(doc, range),
  );
};

export const readTokens = <F>(editor: Editor) =>
  applyImplicitAnds(documentToTokens<F>(editor.state.doc));

export const readTrees = <F>(editor: Editor) => {
  const result = tokensToTrees(readTokens<F>(editor));
  return result.type === "ok" ? result.trees : undefined;
};

export const replaceDocument = <F>(
  editor: Editor,
  tokens: TokensByTree<F>,
  { emitUpdate = true }: { emitUpdate?: boolean } = {},
) => {
  editor
    .chain()
    .setMeta(DOCUMENT_REPLACED_META, true)
    .setContent(tokensToContent(tokens), { emitUpdate })
    .run();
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

/**
 * Where the filter of the open external editor goes: over the pill that it edits, or at
 * its position when the filter is new. Null when that pill or position is gone.
 */
export const getExternalEditorRange = (state: EditorState): Range | null => {
  const target = getExternalEditorTarget(state);
  const isInTargetTree =
    target !== null &&
    !target.isLost &&
    getTreeIndexAt(state.doc, target.pos) === target.treeIndex;
  if (!target || !isInTargetTree) {
    return null;
  }
  if (target.filter === undefined) {
    return { from: target.pos, to: target.pos };
  }
  const node = state.doc.nodeAt(target.pos);
  const token = isPillNode(node) ? getPillToken(node) : null;
  return node && token?.filter === target.filter
    ? { from: target.pos, to: target.pos + node.nodeSize }
    : null;
};

/** The trees of a completed document, or undefined when it has an error that the Bar can't fix */
export const readNormalizedTrees = <F>(doc: PmNode) => {
  const result = tokensToTrees(normalizeTokens(documentToTokens<F>(doc)));
  return result.type === "ok" ? result.trees : undefined;
};

/**
 * The tree that placing `token` from the open external editor gives. Null when the place
 * of the filter is gone, or when the Bar has an error that it can't fix.
 */
export const previewExternalEditorChange = <F>(
  state: EditorState,
  token: PillToken<F>,
  targetTree: number,
): FilterTree<F> | null => {
  const range = getExternalEditorRange(state);
  if (!range) {
    return null;
  }
  const { tr } = state;
  insertPill(tr, range, token, targetTree);
  return readNormalizedTrees<F>(tr.doc)?.at(targetTree) ?? null;
};
