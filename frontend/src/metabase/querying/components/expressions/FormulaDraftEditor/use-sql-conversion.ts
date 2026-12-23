import { unifiedMergeView } from "@codemirror/merge";
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import * as Lib from "metabase-lib";

import { useDiffControls } from "../../CodeMirrorEditor/use-diff-controls";

import {
  convertSqlToExpression,
  isLargeChange,
  looksLikeSql,
} from "./sql-conversion";
import type { FormulaDraftState } from "./use-formula-draft";

type ConversionReview = {
  original: string;
  converted: string;
  proposed: string;
};

type UseSqlConversionOptions = {
  draft: Pick<
    FormulaDraftState,
    "source" | "error" | "compile" | "formatIfValid" | "onSourceChange"
  >;
  isEnabled: boolean;
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  onChoose: () => void;
};

/**
 * After a Run fails on SQL, offers the conversion when it compiles in this step. A large
 * conversion waits in a review, and the draft changes only on Accept.
 *
 * A review is dropped when the draft changes, when the editor leaves code mode, or when
 * the query changes so that the conversion, still unedited, no longer compiles.
 */
export function useSqlConversion({
  draft,
  isEnabled,
  query,
  stageIndex,
  availableColumns,
  onChoose,
}: UseSqlConversionOptions) {
  const { source, error, compile, formatIfValid, onSourceChange } = draft;
  const [storedReview, setStoredReview] = useState<ConversionReview | null>(
    null,
  );
  const review = useMemo(() => {
    if (
      !isEnabled ||
      storedReview === null ||
      storedReview.original !== source
    ) {
      return null;
    }
    const isUnedited = storedReview.proposed === storedReview.converted;
    const isInvalidated =
      isUnedited && compile(storedReview.proposed).error !== null;
    return isInvalidated ? null : storedReview;
  }, [isEnabled, storedReview, source, compile]);
  useEffect(() => {
    if (storedReview !== null && review === null) {
      setStoredReview(null);
    }
  }, [storedReview, review]);

  // a conversion that finishes formatting checks the draft and the query of that moment
  const sourceRef = useRef(source);
  const compileRef = useRef(compile);
  useLayoutEffect(() => {
    sourceRef.current = source;
    compileRef.current = compile;
  }, [source, compile]);

  const columnNames = useMemo(
    () =>
      availableColumns.map(
        (column) => Lib.displayInfo(query, stageIndex, column).longDisplayName,
      ),
    [query, stageIndex, availableColumns],
  );

  const hasHint =
    isEnabled && error !== null && review === null && looksLikeSql(source);
  const conversion = useMemo(() => {
    if (!hasHint) {
      return null;
    }
    const converted = convertSqlToExpression(source, columnNames);
    const isValid = converted !== source && compile(converted).error === null;
    return isValid ? converted : null;
  }, [hasHint, source, columnNames, compile]);

  const convert = useCallback(async () => {
    if (conversion === null) {
      return;
    }
    const original = source;
    const proposed = await formatIfValid(conversion);
    const isStale =
      proposed === null ||
      sourceRef.current !== original ||
      compileRef.current(proposed).error !== null;
    if (isStale) {
      return;
    }
    if (isLargeChange(original, proposed)) {
      setStoredReview({ original, converted: proposed, proposed });
    } else {
      onSourceChange(proposed);
    }
    onChoose();
  }, [conversion, source, formatIfValid, onSourceChange, onChoose]);

  const accept = useCallback(() => {
    if (review === null) {
      return;
    }
    setStoredReview(null);
    onSourceChange(review.proposed);
    onChoose();
  }, [review, onSourceChange, onChoose]);

  const reject = useCallback(() => {
    setStoredReview(null);
    onChoose();
  }, [onChoose]);

  const changeProposed = useCallback((proposed: string) => {
    setStoredReview((review) => review && { ...review, proposed });
  }, []);

  const diffControls = useDiffControls({
    isEnabled: review !== null,
    onAcceptProposed: accept,
    onRejectProposed: reject,
  });
  const original = review?.original;
  const diffExtensions = diffControls.extensions;
  // a new extension list resets the editor, so it changes only when a review starts or ends
  const reviewExtensions = useMemo(
    () =>
      original === undefined
        ? []
        : [
            unifiedMergeView({ original, mergeControls: false }),
            ...diffExtensions,
          ],
    [original, diffExtensions],
  );

  return {
    hint: hasHint ? { canConvert: conversion !== null } : null,
    review,
    reviewExtensions,
    diffControls,
    convert,
    accept,
    reject,
    changeProposed,
  };
}
