import { type Editor, Extension, InputRule, findChildren } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { Plugin, type Transaction } from "@tiptap/pm/state";

import { PAREN_TEXT } from "../../../model";
import { insertBoolOp } from "../../commands";
import { getDraftPart, getEditedPill, pillContent } from "../../nodes/nodes";
import { type DraftNode, isDraftNode } from "../../nodes/types";
import { insertDraftWithText } from "../layout";
import { findDraftAt, getDraftRange, hasParts } from "../read";
import type { DraftPos } from "../types";

/** Restores the previous pill for draft, or if empty, removes draft node altogether */
export const abandonDraft = (transaction: Transaction, draft: DraftPos) => {
  const range = getDraftRange(draft);
  const pill = getEditedPill(draft.node);
  if (!pill || isEmptyDraft(draft.node)) {
    return transaction.delete(range.from, range.to);
  }
  return transaction.replaceWith(
    range.from,
    range.to,
    transaction.doc.type.schema.nodeFromJSON(pillContent(pill)),
  );
};

const createBoolOpRule = () =>
  new InputRule({
    find: /^(and|or) $/i,
    handler: ({ state, chain, match }) => {
      const draft = findDraftAt(state.selection.$from);
      if (!draft || hasParts(draft.node)) {
        return null;
      }
      const type = match[1].toLowerCase() === "or" ? "or" : "and";
      insertBoolOp({ chain, state, range: getDraftRange(draft) }, type);
    },
  });

const createTyping = (editor: Editor) =>
  new Plugin({
    props: {
      handleTextInput: (view, from, to, text) => {
        if (findDraftAt(view.state.selection.$from)) {
          return false;
        }
        const isParen = Object.values(PAREN_TEXT).includes(text);
        if (isParen) {
          return false;
        }
        if (text.trim() !== "") {
          insertDraftWithText(editor, { from, to }, text);
        }
        return true;
      },
    },
  });

// A draft with only the input of an edited part isn't empty: e.g. the column
// of a new filter, edited after ← from the operator
const isEmptyDraft = (draft: DraftNode) =>
  !hasParts(draft) &&
  draft.textContent === "" &&
  getDraftPart(draft.child(0)) === null;

const getAllDrafts = (doc: PmNode): DraftPos[] =>
  findChildren(doc, isDraftNode).flatMap(({ node, pos }) =>
    isDraftNode(node) ? [{ node, pos }] : [],
  );

const removeLeftoverDrafts = (transaction: Transaction) => {
  const caretDraft = findDraftAt(transaction.selection.$from);
  const drafts = getAllDrafts(transaction.doc).filter(
    ({ node }) => node !== caretDraft?.node || isEmptyDraft(node),
  );
  drafts.reverse().forEach((draft) => {
    abandonDraft(transaction, draft);
  });
  return transaction;
};

/**
 * A Draft is the filter being typed: text in the Bar, framed. It lives while the
 * caret is in it: leaving it or emptying it removes it.
 */
export const createDraftLifecycle = () =>
  Extension.create({
    name: "draftLifecycle",
    priority: 1100,
    addInputRules: () => [createBoolOpRule()],
    addProseMirrorPlugins() {
      return [
        createTyping(this.editor),
        new Plugin({
          appendTransaction: (transactions, _, state) => {
            const isChanged = transactions.some(
              ({ docChanged, selectionSet }) => docChanged || selectionSet,
            );
            return isChanged ? removeLeftoverDrafts(state.tr) : null;
          },
        }),
      ];
    },
  });
