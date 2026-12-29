import type { ChangeEvent, FocusEvent } from "react";
import { useState } from "react";
import { t } from "ttag";

import * as Lib from "metabase-lib";

import { LimitInput } from "../../../components/LimitInput";
import type { NotebookStepProps } from "../../types";
import { NotebookCell } from "../NotebookCell";

import { isLimitValid, parseLimit } from "./util";

export function LimitStep({
  query,
  step,
  color,
  updateQuery,
  readOnly,
}: NotebookStepProps) {
  const { stageIndex } = step;

  const limit = Lib.currentLimit(query, stageIndex);
  const limitReadOnly =
    readOnly ||
    (limit === 0 &&
      Lib.aggregations(query, stageIndex).length > 0 &&
      Lib.breakouts(query, stageIndex).length === 0);
  const [value, setValue] = useState(typeof limit === "number" ? limit : "");

  const updateLimit = (nextLimit: number) => {
    if (!limitReadOnly && isLimitValid(nextLimit)) {
      updateQuery(Lib.limit(query, stageIndex, nextLimit));
    }
  };

  const handleBlur = (event: FocusEvent<HTMLInputElement>) => {
    updateLimit(parseLimit(event.target.value));
  };

  const handleChange = (event: ChangeEvent<HTMLInputElement>) => {
    setValue(event.target.value);

    const isFocused = event.target === document.activeElement;
    if (!isFocused) {
      updateLimit(parseLimit(event.target.value));
    }
  };

  return (
    <NotebookCell color={color}>
      <LimitInput
        type="number"
        min={1}
        value={value}
        placeholder={t`Enter a limit`}
        small
        onBlur={handleBlur}
        onChange={handleChange}
        readOnly={limitReadOnly}
      />
    </NotebookCell>
  );
}
