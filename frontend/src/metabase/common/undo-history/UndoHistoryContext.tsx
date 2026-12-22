import {
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useMemo,
} from "react";
import { useLatest } from "react-use";

export type UndoHistoryContextValue = {
  canUndo: boolean;
  canRedo: boolean;
  undo: () => Promise<void>;
  redo: () => Promise<void>;
};

const UndoHistoryContext = createContext<UndoHistoryContextValue | null>(null);

type UndoHistoryProviderProps = {
  canUndo: boolean;
  canRedo: boolean;
  /** Restores the previous step. */
  onUndo: () => Promise<void>;
  /** Restores the next step. */
  onRedo: () => Promise<void>;
  children?: ReactNode;
};

/** Gives the page's undo history to the components below it. */
export function UndoHistoryProvider({
  canUndo,
  canRedo,
  onUndo,
  onRedo,
  children,
}: UndoHistoryProviderProps) {
  const callbacksRef = useLatest({ onUndo, onRedo });

  const undo = useCallback(() => callbacksRef.current.onUndo(), [callbacksRef]);
  const redo = useCallback(() => callbacksRef.current.onRedo(), [callbacksRef]);

  const value = useMemo(
    () => ({ canUndo, canRedo, undo, redo }),
    [canUndo, canRedo, undo, redo],
  );

  return (
    <UndoHistoryContext.Provider value={value}>
      {children}
    </UndoHistoryContext.Provider>
  );
}

/** The undo history of the page. Throws outside an `UndoHistoryProvider`. */
export function useUndoHistory(): UndoHistoryContextValue {
  const history = useContext(UndoHistoryContext);
  if (history === null) {
    throw new Error(
      "useUndoHistory must be used within an UndoHistoryProvider",
    );
  }
  return history;
}
