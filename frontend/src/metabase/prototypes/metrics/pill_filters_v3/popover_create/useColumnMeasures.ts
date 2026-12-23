import { useState } from "react";
import { useLatest } from "react-use";

import { useListMeasuresQuery } from "metabase/api";

import { useInlineMeasures } from "../inlineCreate";

import {
  type ColumnMeasure,
  columnMeasureName,
  expressionIdOfMeasure,
  parseColumnMeasureId,
} from "./columnMeasures";

/**
 * Bar below: columns picked in the bar, saved as measures. The editor
 * renders `pending` pills while they save, and offers the function and the
 * name of the ones in `created` on their pills.
 */
export function useColumnMeasures({
  onCreated,
  onFailed,
}: {
  /** The pill's measure is saved: put it in place of the draft. */
  onCreated: (tokenKey: string, measureId: string) => void;
  onFailed: (tokenKey: string) => void;
}) {
  const { data: measures = [] } = useListMeasuresQuery();
  const { create, update } = useInlineMeasures();
  const [pending, setPending] = useState<Record<string, ColumnMeasure>>({});
  // Measures made here, by id: only their pills can switch the function.
  const [created, setCreated] = useState<Record<string, ColumnMeasure>>({});
  // The bar changes while a measure saves: call what the latest render passed.
  const callbacks = useLatest({ onCreated, onFailed });

  const start = async (tokenKey: string, itemId: string) => {
    const spec = { ...parseColumnMeasureId(itemId), isRenamed: false };
    setPending((current) => ({ ...current, [tokenKey]: spec }));
    const measureId = await create(
      spec.table,
      expressionIdOfMeasure(spec),
      columnMeasureName(spec.fn, spec.column),
    ).catch(() => null);
    setPending(({ [tokenKey]: _done, ...rest }) => rest);
    if (measureId) {
      setCreated((current) => ({ ...current, [measureId]: spec }));
      callbacks.current.onCreated(tokenKey, measureId);
    } else {
      callbacks.current.onFailed(tokenKey);
    }
  };

  const save = async (measureId: string, next: ColumnMeasure, name: string) => {
    const previous = created[measureId];
    setCreated((current) => ({ ...current, [measureId]: next }));
    const isSaved = await update(
      measureId,
      next.table,
      expressionIdOfMeasure(next),
      name,
    ).catch(() => false);
    if (!isSaved) {
      setCreated((current) => ({ ...current, [measureId]: previous }));
    }
  };

  /** A new function; the name follows it unless it was renamed by hand. */
  const changeFunction = (measureId: string, fn: string, name: string) => {
    const spec = created[measureId];
    const next = { ...spec, fn };
    save(
      measureId,
      next,
      spec.isRenamed ? name : columnMeasureName(fn, spec.column),
    );
  };

  const rename = (measureId: string, name: string) => {
    save(measureId, { ...created[measureId], isRenamed: true }, name);
  };

  return { measures, pending, created, start, changeFunction, rename };
}
