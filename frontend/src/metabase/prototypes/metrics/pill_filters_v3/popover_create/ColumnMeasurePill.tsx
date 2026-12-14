import cx from "classnames";
import { useState } from "react";

import { Loader } from "metabase/ui";

import ExplorerS from "../../explorer_v3/Explorer.module.css";

import S from "./MeasurePopover.module.css";
import { type ColumnMeasure, columnMeasureName } from "./columnMeasures";

/** Bar below: the pill of a column picked in the bar, while its measure saves. */
export function ColumnMeasureDraft({ spec }: { spec: ColumnMeasure }) {
  return (
    <span className={cx(ExplorerS.pill, S.ghost)}>
      {columnMeasureName(spec.fn, spec.column)}
      <Loader size="xs" ml="xs" />
    </span>
  );
}

/** Bar below: the measure's name, edited in its pill. */
export function PillRenameInput({
  name,
  onCommit,
  onCancel,
}: {
  name: string;
  onCommit: (name: string) => void;
  onCancel: () => void;
}) {
  const [value, setValue] = useState(name);
  const commit = () => {
    const next = value.trim();
    if (next !== "" && next !== name) {
      onCommit(next);
    } else {
      onCancel();
    }
  };
  return (
    <input
      className={S.pillRename}
      aria-label="Measure name"
      value={value}
      size={Math.max(value.length, 4)}
      autoFocus
      onFocus={(event) => event.currentTarget.select()}
      onChange={(event) => setValue(event.currentTarget.value)}
      onBlur={commit}
      onKeyDown={(event) => {
        event.stopPropagation();
        if (event.key === "Enter") {
          event.preventDefault();
          commit();
        }
        if (event.key === "Escape") {
          event.preventDefault();
          onCancel();
        }
      }}
    />
  );
}
