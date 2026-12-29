import {
  type ReactNode,
  type RefObject,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import { useBeforeUnload } from "metabase/common/hooks/use-before-unload";
import { OverlayStackItem } from "metabase/ui";
import * as Lib from "metabase-lib";

import { CloseModal } from "../../../components/expressions/Editor/CloseModal";
import { UnappliedNotebookDraftContext } from "../../unapplied-draft";

import type {
  EditorFocusRequest,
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
  const [activeEditor, setActiveEditor] = useState<NotebookEditor | null>(null);
  const [isDirty, setIsDirtyState] = useState(false);
  const [pendingAction, setPendingAction] = useState<(() => void) | null>(null);
  const [focusRequest, setFocusRequest] = useState<EditorFocusRequest | null>(
    null,
  );
  // event handlers read the latest value before React renders again
  const isDirtyRef = useRef(false);
  const sessionRef = useRef(0);
  const discardListenerRef = useRef<(() => void) | null>(null);

  const setIsDirty = useCallback((isDirty: boolean) => {
    isDirtyRef.current = isDirty;
    setIsDirtyState(isDirty);
  }, []);

  const closeEditor = useCallback(() => {
    setIsDirty(false);
    setActiveEditor(null);
  }, [setIsDirty]);

  const registerDiscardListener = useCallback((listener: () => void) => {
    discardListenerRef.current = listener;
    return () => {
      discardListenerRef.current = null;
    };
  }, []);

  const discardEditor = useCallback(() => {
    if (isDirtyRef.current) {
      discardListenerRef.current?.();
    }
    closeEditor();
  }, [closeEditor]);

  const runAfterDiscard = useCallback((action: () => void) => {
    if (isDirtyRef.current) {
      // A delayed pill click must not replace the action that opened the dialog.
      setPendingAction((pending) => pending ?? action);
    } else {
      action();
    }
  }, []);

  const openEditor = useCallback(
    (stepId: string, target: NotebookEditorTarget) => {
      if (activeEditor && isSameEditor(activeEditor, stepId, target)) {
        return;
      }
      runAfterDiscard(() => {
        setIsDirty(false);
        sessionRef.current += 1;
        setActiveEditor({ stepId, target, session: sessionRef.current });
      });
    },
    [activeEditor, runAfterDiscard, setIsDirty],
  );

  const focusActiveEditor = useCallback(
    () => setFocusRequest({ session: sessionRef.current }),
    [],
  );

  const handleKeepEditing = () => {
    setPendingAction(null);
    focusActiveEditor();
  };

  const handleDiscard = () => {
    const action = pendingAction;
    setPendingAction(null);
    discardEditor();
    action?.();
  };

  const unappliedDraftHost = useContext(UnappliedNotebookDraftContext);
  useEffect(
    () =>
      unappliedDraftHost?.register({
        hasChanges: () => isDirtyRef.current,
        discard: discardEditor,
        keepEditing: focusActiveEditor,
        cancelPendingAction: () => setPendingAction(null),
        runAfterDiscard,
      }),
    [unappliedDraftHost, discardEditor, focusActiveEditor, runAfterDiscard],
  );
  useBeforeUnload(
    unappliedDraftHost !== null && isDirty && activeEditor !== null,
  );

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
      focusRequest,
      openEditor,
      closeEditor,
      setIsDirty,
      registerDiscardListener,
      runAfterDiscard,
      sidePanelContainer,
    }),
    [
      activeEditor,
      isDirty,
      isDiscardPending,
      focusRequest,
      openEditor,
      closeEditor,
      setIsDirty,
      registerDiscardListener,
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
          onKeepEditing={handleKeepEditing}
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
