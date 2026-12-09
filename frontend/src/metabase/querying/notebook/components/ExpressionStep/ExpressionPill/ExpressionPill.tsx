import type { ReactNode } from "react";

import { Icon } from "metabase/ui";

import type { NotebookStepProps } from "../../../types";
import { NotebookCellItem } from "../../NotebookCell";

import S from "./ExpressionPill.module.css";

type ExpressionPillProps = {
  color: NotebookStepProps["color"];
  label: ReactNode;
  readOnly?: boolean;
  onClick?: () => void;
  onRemove?: () => void;
};

export function ExpressionPill({
  color,
  label,
  readOnly,
  onClick,
  onRemove,
}: ExpressionPillProps) {
  return (
    <NotebookCellItem color={color} readOnly={readOnly} onClick={onClick}>
      {label}
      {onRemove != null && (
        <Icon
          className={S.closeIcon}
          name="close"
          onClick={(event) => {
            event.stopPropagation();
            onRemove();
          }}
        />
      )}
    </NotebookCellItem>
  );
}
