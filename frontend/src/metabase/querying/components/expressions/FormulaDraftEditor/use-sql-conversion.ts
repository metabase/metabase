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
  trackSqlConversionCompleted,
  trackSqlConversionOffered,
} from "./analytics";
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
  acceptError: string | null;
};

type UseSqlConversionOptions = {
  draft: Pick<
    FormulaDraftState,
    | "location"
    | "source"
    | "error"
    | "compile"
    | "formatIfValid"
    | "onSourceChange"
  >;
  isEnabled: boolean;
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  onChoose: () => void;
};

/**
 * After a Run fails on SQL, offers the conversion when it compiles in this step. A large
 * conversion waits in a review, and only Accept of a proposal that compiles changes the draft.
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
  const { location, source, error, compile, formatIfValid, onSourceChange } =
    draft;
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

  const hasHint =
    isEnabled && error !== null && review === null && looksLikeSql(source);
  const conversion = useMemo(() => {
    if (!hasHint) {
      return null;
    }
    const columnNames = availableColumns.map(
      (column) => Lib.displayInfo(query, stageIndex, column).longDisplayName,
    );
    const converted = convertSqlToExpression(source, columnNames);
    const isValid = converted !== source && compile(converted).error === null;
    return isValid ? converted : null;
  }, [hasHint, source, query, stageIndex, availableColumns, compile]);

  // the same offer shows again after Reject or a mode switch
  const offeredSourceRef = useRef<string | null>(null);
  useEffect(() => {
    if (conversion !== null && offeredSourceRef.current !== source) {
      offeredSourceRef.current = source;
      trackSqlConversionOffered(location);
    }
  }, [conversion, source, location]);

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
      setStoredReview({
        original,
        converted: proposed,
        proposed,
        acceptError: null,
      });
    } else {
      // a second click that is still formatting must not convert again
      sourceRef.current = proposed;
      onSourceChange(proposed);
      trackSqlConversionCompleted(location, "converted");
    }
    onChoose();
  }, [conversion, source, location, formatIfValid, onSourceChange, onChoose]);

  const accept = useCallback(() => {
    if (review === null) {
      return;
    }
    const { error } = compile(review.proposed);
    if (error !== null) {
      setStoredReview({ ...review, acceptError: error.message });
      return;
    }
    setStoredReview(null);
    onSourceChange(review.proposed);
    trackSqlConversionCompleted(location, "accepted");
    onChoose();
  }, [review, compile, location, onSourceChange, onChoose]);

  const reject = useCallback(() => {
    setStoredReview(null);
    trackSqlConversionCompleted(location, "rejected");
    onChoose();
  }, [location, onChoose]);

  const changeProposed = useCallback((proposed: string) => {
    setStoredReview(
      (review) => review && { ...review, proposed, acceptError: null },
    );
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
