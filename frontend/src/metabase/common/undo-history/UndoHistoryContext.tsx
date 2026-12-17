import {
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
} from "react";
import { useLatest } from "react-use";

import type { UndoHistoryExtensions } from "./history";

export type UndoHistoryExtensionRecordOptions = {
  source?: string;
  coalesceKey?: string;
};

export type UndoHistoryExtensionRecordInput = {
  extensions: UndoHistoryExtensions;
  source: string;
  coalesceKey?: string;
};

type ApplyExtensionState = (state: unknown) => void;

export type UndoHistoryContextValue = {
  canUndo: boolean;
  canRedo: boolean;
  undo: () => Promise<void>;
  redo: () => Promise<void>;
  recordExtensionState: (
    name: string,
    state: unknown,
    options?: UndoHistoryExtensionRecordOptions,
  ) => void;
  registerExtension: (
    name: string,
    applyState: ApplyExtensionState,
  ) => () => void;
};

const UndoHistoryContext = createContext<UndoHistoryContextValue | null>(null);

type UndoHistoryProviderProps = {
  canUndo: boolean;
  canRedo: boolean;
  /** Restores the previous step. Resolves to the extension state of that step, or `null` when nothing was restored. */
  onUndo: () => Promise<UndoHistoryExtensions | null>;
  /** Restores the next step. Resolves to the extension state of that step, or `null` when nothing was restored. */
  onRedo: () => Promise<UndoHistoryExtensions | null>;
  /** Adds a step in which only the state of extensions changes. */
  onRecordExtensionState: (input: UndoHistoryExtensionRecordInput) => void;
  children?: ReactNode;
};

/**
 * Gives the page's undo history to the components below it.
 * On undo and redo, editors that keep state outside the snapshot get that state back.
 */
export function UndoHistoryProvider({
  canUndo,
  canRedo,
  onUndo,
  onRedo,
  onRecordExtensionState,
  children,
}: UndoHistoryProviderProps) {
  const extensionsRef = useRef(new Map<string, ApplyExtensionState>());
  const callbacksRef = useLatest({ onUndo, onRedo, onRecordExtensionState });

  const applyExtensions = useCallback(
    (extensions: UndoHistoryExtensions | null) => {
      if (extensions == null) {
        return;
      }
      extensionsRef.current.forEach((applyState, name) =>
        applyState(extensions[name]),
      );
    },
    [],
  );

  const undo = useCallback(async () => {
    applyExtensions(await callbacksRef.current.onUndo());
  }, [applyExtensions, callbacksRef]);

  const redo = useCallback(async () => {
    applyExtensions(await callbacksRef.current.onRedo());
  }, [applyExtensions, callbacksRef]);

  const recordExtensionState = useCallback(
    (
      name: string,
      state: unknown,
      { source = name, coalesceKey }: UndoHistoryExtensionRecordOptions = {},
    ) => {
      callbacksRef.current.onRecordExtensionState({
        extensions: { [name]: state },
        source,
        coalesceKey,
      });
    },
    [callbacksRef],
  );

  const registerExtension = useCallback(
    (name: string, applyState: ApplyExtensionState) => {
      extensionsRef.current.set(name, applyState);
      return () => {
        if (extensionsRef.current.get(name) === applyState) {
          extensionsRef.current.delete(name);
        }
      };
    },
    [],
  );

  const value = useMemo(
    () => ({
      canUndo,
      canRedo,
      undo,
      redo,
      recordExtensionState,
      registerExtension,
    }),
    [canUndo, canRedo, undo, redo, recordExtensionState, registerExtension],
  );

  return (
    <UndoHistoryContext.Provider value={value}>
      {children}
    </UndoHistoryContext.Provider>
  );
}

/** The undo history of the page, or `null` outside an `UndoHistoryProvider`. */
export function useUndoHistory(): UndoHistoryContextValue | null {
  return useContext(UndoHistoryContext);
}

/**
 * Connects an editor that keeps state outside the snapshot to the undo history.
 *
 * On undo and redo, `applyState` gets the editor's state in the restored step, or `undefined` when the
 * step has none; with `undefined`, the editor must build its state from the page.
 * Returns `recordState`, which adds a step with the editor's new state. Outside an `UndoHistoryProvider`,
 * the hook does nothing.
 */
export function useUndoHistoryExtension(
  name: string,
  applyState: (state: unknown) => void,
) {
  const history = useUndoHistory();
  const applyStateRef = useLatest(applyState);
  const registerExtension = history?.registerExtension;
  const recordExtensionState = history?.recordExtensionState;

  useEffect(
    () => registerExtension?.(name, (state) => applyStateRef.current(state)),
    [name, registerExtension, applyStateRef],
  );

  const recordState = useCallback(
    (state: unknown, options?: UndoHistoryExtensionRecordOptions) =>
      recordExtensionState?.(name, state, options),
    [name, recordExtensionState],
  );

  return { recordState };
}
