import { Extension } from "@tiptap/core";
import { keydownHandler } from "@tiptap/pm/keymap";
import type { Node as PmNode } from "@tiptap/pm/model";
import {
  type Command,
  type EditorState,
  Plugin,
  PluginKey,
  TextSelection,
  type Transaction,
} from "@tiptap/pm/state";
import type { EditorView } from "@tiptap/pm/view";

import { UNDO_HISTORY_PASSTHROUGH_PROPS } from "metabase/common/undo-history";

import {
  applyImplicitAnds,
  isSameTokensByTree,
  normalizeTokens,
} from "../../model";
import {
  documentToTokens,
  hasLooseContent,
  hasPendingEdits,
} from "../document";
import { isInDraftInput } from "../draft/read";

const HISTORY_INPUT_TYPES = ["historyUndo", "historyRedo"];

const syncedDocKey = new PluginKey<PmNode>("syncedDoc");

const hasSameFilters = (doc: PmNode, other: PmNode) =>
  isSameTokensByTree(
    applyImplicitAnds(documentToTokens(doc)),
    applyImplicitAnds(documentToTokens(other)),
  );

const isNormalized = (doc: PmNode) => {
  const tokens = documentToTokens(doc);
  return isSameTokensByTree(tokens, normalizeTokens(tokens));
};

const isContentReplaced = (transaction: Transaction) =>
  transaction.getMeta("preventUpdate") !== undefined;

const getNextSyncedDoc = (transaction: Transaction, syncedDoc: PmNode) => {
  const { doc, docChanged } = transaction;
  const isSynced =
    docChanged &&
    !hasPendingEdits(doc) &&
    (isContentReplaced(transaction) ||
      !hasSameFilters(doc, syncedDoc) ||
      isNormalized(doc));
  return isSynced ? doc : syncedDoc;
};

const hasUnsyncedTokens = (state: EditorState) => {
  const syncedDoc = syncedDocKey.getState(state);
  return (
    syncedDoc !== undefined &&
    !isSameTokensByTree(
      documentToTokens(state.doc),
      documentToTokens(syncedDoc),
    )
  );
};

const restoreSyncedDoc: Command = (state, dispatch) => {
  const { doc, selection, tr } = state;
  const syncedDoc = syncedDocKey.getState(state);
  if (!syncedDoc || hasLooseContent(doc) || !hasUnsyncedTokens(state)) {
    return false;
  }
  const offsetFromEnd = doc.content.size - selection.to;
  const caret = Math.max(0, syncedDoc.content.size - offsetFromEnd);
  tr.replaceWith(0, doc.content.size, syncedDoc.content);
  dispatch?.(tr.setSelection(TextSelection.create(tr.doc, caret)));
  return true;
};

const handleUndoKey = (view: EditorView, event: KeyboardEvent) => {
  const isHandled = keydownHandler({ "Mod-z": restoreSyncedDoc })(view, event);
  if (isHandled) {
    event.stopPropagation();
  }
  return isHandled;
};

/**
 * Blocks browser native actions that could break the editor:
 * - Undo/Redo. The keys go to the page undo (the host's history) instead
 *   except if there are edits not pushed to host yet. Undo drops such edits,
 *   unless there is a draft
 * - Cut, if not inside a draft input (a temporary measure until pill
 *   copy&paste actually works)
 */
export const createBlockedActions = () =>
  Extension.create({
    name: "blockedActions",
    addProseMirrorPlugins: () => [
      new Plugin({
        key: syncedDocKey,
        state: {
          init: (_config, { doc }) => doc,
          apply: getNextSyncedDoc,
        },
        props: {
          attributes: (state) =>
            hasPendingEdits(state.doc) || hasUnsyncedTokens(state)
              ? {}
              : UNDO_HISTORY_PASSTHROUGH_PROPS,
          handleKeyDown: handleUndoKey,
          handleDOMEvents: {
            beforeinput: (_view, event) => {
              if (!HISTORY_INPUT_TYPES.includes(event.inputType)) {
                return false;
              }
              event.preventDefault();
              return true;
            },
            cut: (view, event) => {
              if (isInDraftInput(view.state.selection)) {
                return false;
              }
              event.preventDefault();
              return true;
            },
          },
        },
      }),
    ],
  });
