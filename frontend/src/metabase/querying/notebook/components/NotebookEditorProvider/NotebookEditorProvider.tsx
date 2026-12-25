import {
  type ReactNode,
  type RefObject,
  createContext,
  useCallback,
  useContext,
  useMemo,
  useRef,
  useState,
} from "react";

import { OverlayStackItem } from "metabase/ui";
import * as Lib from "metabase-lib";

import { CloseModal } from "../../../components/expressions/Editor/CloseModal";

import type {
  NotebookEditor,
  NotebookEditorContextValue,
  NotebookEditorTarget,
} from "./types";
import { useHostDialogGuard } from "./use-host-dialog-guard";

const NotebookEditorContext = createContext<NotebookEditorContextValue | null>(
  null,
);

type NotebookEditorProviderProps = {
  rootRef?: RefObject<HTMLElement | null>;
  sidePanelContainer?: HTMLElement | null;
  children: ReactNode;
};

/**
 * Keeps one inline editor open in the notebook, and asks before an action
 * discards its changed draft.
 */
export function NotebookEditorProvider({
  rootRef,
  sidePanelContainer = null,
  children,
}: NotebookEditorProviderProps) {
  const [activeEditor, setActiveEditorState] = useState<NotebookEditor | null>(
    null,
  );
  const [isDirty, setIsDirtyState] = useState(false);
  const [pendingAction, setPendingAction] = useState<(() => void) | null>(null);
  // event handlers and effects read the latest value before React renders again
  const activeEditorRef = useRef<NotebookEditor | null>(null);
  const isDirtyRef = useRef(false);
  const sessionRef = useRef(0);
  // the closing dialog leaves the focus on the page, so Keep editing gives it back
  const focusBeforeDiscardRef = useRef<HTMLElement | null>(null);

  const setActiveEditor = useCallback((editor: NotebookEditor | null) => {
    activeEditorRef.current = editor;
    setActiveEditorState(editor);
  }, []);

  const setIsDirty = useCallback((isDirty: boolean) => {
    isDirtyRef.current = isDirty;
    setIsDirtyState(isDirty);
  }, []);

  const closeEditor = useCallback(() => {
    setIsDirty(false);
    setActiveEditor(null);
  }, [setIsDirty, setActiveEditor]);

  const runAfterDiscard = useCallback((action: () => void) => {
    if (isDirtyRef.current) {
      const { activeElement } = document;
      focusBeforeDiscardRef.current =
        activeElement instanceof HTMLElement ? activeElement : null;
      setPendingAction(() => action);
    } else {
      action();
    }
  }, []);

  const openEditor = useCallback(
    (stepId: string, target: NotebookEditorTarget) => {
      const currentEditor = activeEditorRef.current;
      if (currentEditor && isSameEditor(currentEditor, stepId, target)) {
        return;
      }
      runAfterDiscard(() => {
        setIsDirty(false);
        sessionRef.current += 1;
        setActiveEditor({ stepId, target, session: sessionRef.current });
      });
    },
    [runAfterDiscard, setIsDirty, setActiveEditor],
  );

  const handleDiscard = () => {
    const action = pendingAction;
    setPendingAction(null);
    closeEditor();
    action?.();
  };

  useHostDialogGuard({
    rootRef,
    isEnabled: isDirty && activeEditor != null,
    isDirtyRef,
    runAfterDiscard,
  });

  const isDiscardPending = pendingAction !== null;
  const value = useMemo(
    () => ({
      activeEditor,
      isDirty,
      isDiscardPending,
      openEditor,
      closeEditor,
      setIsDirty,
      runAfterDiscard,
      sidePanelContainer,
    }),
    [
      activeEditor,
      isDirty,
      isDiscardPending,
      openEditor,
      closeEditor,
      setIsDirty,
      runAfterDiscard,
      sidePanelContainer,
    ],
  );

  return (
    <NotebookEditorContext.Provider value={value}>
      {children}
      <OverlayStackItem opened={isDirty && activeEditor != null} />
      {pendingAction != null && (
        <CloseModal
          onKeepEditing={() => {
            setPendingAction(null);
            const element = getDraftInputToFocus(
              focusBeforeDiscardRef.current,
              rootRef?.current ?? document.body,
            );
            requestAnimationFrame(() => element?.focus());
          }}
          onDiscardChanges={handleDiscard}
        />
      )}
    </NotebookEditorContext.Provider>
  );
}

export function useNotebookEditor(): NotebookEditorContextValue {
  const context = useContext(NotebookEditorContext);
  if (context == null) {
    throw new Error(
      "useNotebookEditor must be used within a NotebookEditorProvider",
    );
  }
  return context;
}

export function useRunAfterDiscard() {
  const context = useContext(NotebookEditorContext);
  return context?.runAfterDiscard ?? runImmediately;
}

const EDITOR_SELECTOR = '[data-testid="expression-editor"]';

/** The element that had the focus in the editor, or else the editor's formula or prompt */
function getDraftInputToFocus(
  focusedElement: HTMLElement | null,
  root: HTMLElement,
) {
  if (focusedElement?.closest(EDITOR_SELECTOR)) {
    return focusedElement;
  }
  return root.querySelector<HTMLElement>(
    `${EDITOR_SELECTOR} textarea, ${EDITOR_SELECTOR} [contenteditable="true"]`,
  );
}

function runImmediately(action: () => void) {
  action();
}

function isSameEditor(
  editor: NotebookEditor,
  stepId: string,
  target: NotebookEditorTarget,
) {
  if (editor.stepId !== stepId) {
    return false;
  }
  if (editor.target.type === "edit" && target.type === "edit") {
    return Lib.isSameClause(editor.target.clause, target.clause);
  }
  const isFunctionPick =
    target.type === "new" && target.initialExpressionClause !== undefined;
  return !isFunctionPick && editor.target.type === target.type;
}
