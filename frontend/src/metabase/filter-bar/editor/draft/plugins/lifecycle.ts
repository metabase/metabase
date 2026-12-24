import { type Editor, Extension, findChildren } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { Plugin, type Transaction } from "@tiptap/pm/state";

import { isDraftNode } from "../../nodes/types";
import { exitDraft } from "../actions";
import { findDraftAt, isEmptyDraft } from "../read";
import type { DraftPos } from "../types";

const getAllDrafts = (doc: PmNode): DraftPos[] =>
  findChildren(doc, isDraftNode).flatMap(({ node, pos }) =>
    isDraftNode(node) ? [{ node, pos }] : [],
  );

const exitLeftoverDrafts = (editor: Editor, transaction: Transaction) => {
  const caretDraft = findDraftAt(transaction.selection.$from);
  const drafts = getAllDrafts(transaction.doc).filter(
    ({ node }) => node !== caretDraft?.node || isEmptyDraft(node),
  );
  drafts.reverse().forEach((draft) => {
    exitDraft(editor, transaction, draft, "commit");
  });
  return transaction;
};

/** Exits drafts after caret leaves them (and removes empty drafts) */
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
            return isChanged ? exitLeftoverDrafts(this.editor, state.tr) : null;
          },
        }),
      ];
    },
  });
