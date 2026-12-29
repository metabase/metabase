import cx from "classnames";
import {
  type ReactNode,
  createContext,
  useContext,
  useMemo,
  useState,
} from "react";

import { Box } from "metabase/ui";

import S from "./ExpressionListSlot.module.css";

type ExpressionListSlotContextValue = {
  slot: HTMLElement | null;
  setSlot: (slot: HTMLElement | null) => void;
};

const ExpressionListSlotContext = createContext<ExpressionListSlotContextValue>(
  { slot: null, setSlot: () => {} },
);

export function ExpressionListSlotProvider({
  children,
}: {
  children: ReactNode;
}) {
  const [slot, setSlot] = useState<HTMLElement | null>(null);
  const value = useMemo(() => ({ slot, setSlot }), [slot]);
  return (
    <ExpressionListSlotContext.Provider value={value}>
      {children}
    </ExpressionListSlotContext.Provider>
  );
}

/** The sidebar for the list of expressions of a formula editor in a popover */
export function ExpressionListSlotTarget({
  isOverlay = false,
}: {
  isOverlay?: boolean;
}) {
  const { setSlot } = useContext(ExpressionListSlotContext);
  return (
    <Box
      ref={setSlot}
      className={cx(S.slot, { [S.overlay]: isOverlay })}
      data-ignore-editor-clicks="true"
    />
  );
}

export function useExpressionListSlot(): HTMLElement | null {
  return useContext(ExpressionListSlotContext).slot;
}
