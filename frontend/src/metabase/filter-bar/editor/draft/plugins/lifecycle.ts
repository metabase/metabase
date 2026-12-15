import { type Editor, Extension, findChildren } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { Plugin, type Transaction } from "@tiptap/pm/state";

import { isDraftNode } from "../../nodes/types";
import { removeDraft } from "../actions";
import { findDraftAt, isEmptyDraft } from "../read";
import type { DraftPos } from "../types";

const getAllDrafts = (doc: PmNode): DraftPos[] =>
  findChildren(doc, isDraftNode).flatMap(({ node, pos }) =>
    isDraftNode(node) ? [{ node, pos }] : [],
  );

const removeLeftoverDrafts = (editor: Editor, transaction: Transaction) => {
  const caretDraft = findDraftAt(transaction.selection.$from);
  const drafts = getAllDrafts(transaction.doc).filter(
    ({ node }) => node !== caretDraft?.node || isEmptyDraft(node),
  );
  drafts.reverse().forEach((draft) => {
    removeDraft(editor, transaction, draft, "commit");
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
    addProseMirrorPlugins() {
      return [
        new Plugin({
          appendTransaction: (transactions, _, state) => {
            const isChanged = transactions.some(
              ({ docChanged, selectionSet }) => docChanged || selectionSet,
            );
            return isChanged
              ? removeLeftoverDrafts(this.editor, state.tr)
              : null;
          },
        }),
      ];
    },
  });
