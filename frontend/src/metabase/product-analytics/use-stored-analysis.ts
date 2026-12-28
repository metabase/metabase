import { useCallback, useEffect, useMemo } from "react";
import _ from "underscore";

import { useLocation, useNavigate } from "metabase/router";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type { JsProductAnalysis } from "metabase-types/api";

import { decodeAnalysis, encodeAnalysis } from "./url-state";

// A drill is what the user is looking at, not a change to the analysis.
const withoutDrill = (analysis: LibAnalysis.Analysis) =>
  LibAnalysis.updateAnalysis(analysis, { drill: null });

const areAnalysesEqual = (
  analysis1: LibAnalysis.Analysis,
  analysis2: LibAnalysis.Analysis,
) =>
  _.isEqual(
    LibAnalysis.toJsAnalysis(analysis1),
    LibAnalysis.toJsAnalysis(analysis2),
  );

// Whether the analyses run the same query. One that can't be built runs none,
// which differs from any other.
const areQueriesEqual = (
  analysis1: LibAnalysis.Analysis,
  analysis2: LibAnalysis.Analysis,
) => {
  try {
    return Lib.areQueriesEqual(
      Lib.toJsQuery(LibAnalysis.buildQuery(withoutDrill(analysis1))),
      Lib.toJsQuery(LibAnalysis.buildQuery(withoutDrill(analysis2))),
    );
  } catch {
    return false;
  }
};

/** `null` when the hash isn't an analysis, or holds an invalid one. */
const readHashAnalysis = (
  hash: string,
  metadataProvider: Lib.MetadataProvider,
): LibAnalysis.Analysis | null => {
  const jsAnalysis = decodeAnalysis(hash);
  if (jsAnalysis === null) {
    return null;
  }
  try {
    return LibAnalysis.fromJsAnalysis(metadataProvider, jsAnalysis);
  } catch {
    return null;
  }
};

type UseStoredAnalysisOptions = {
  /**
   * The analysis without unsaved changes: the saved one, or for a new
   * analysis, one with every default. Undefined until it's known.
   */
  savedAnalysis: JsProductAnalysis | undefined;
  metadataProvider: Lib.MetadataProvider;
};

type UseStoredAnalysisResult = {
  /**
   * The saved analysis with the user's changes. Undefined along with
   * `savedAnalysis`.
   */
  analysis: LibAnalysis.Analysis | undefined;
  /** The analysis's display info. Undefined along with `analysis`. */
  analysisInfo: LibAnalysis.AnalysisDisplayInfo | undefined;
  /** Whether the analysis differs from the saved one. */
  hasUnsavedChanges: boolean;
  /**
   * Whether the analysis still runs the saved one's query, with no changes or
   * only ones like the chart's display. While `analysis` isn't known, only
   * without a hash, so that the saved query doesn't run only to be replaced.
   */
  shouldRunSavedQuery: boolean;
  onChangeAnalysis: (changes: LibAnalysis.AnalysisChanges) => void;
  onDiscardChanges: () => void;
};

/**
 * An analysis, with unsaved changes kept in the URL hash so a reload keeps
 * them. Each change adds a history entry, so browser back and forward step
 * through changes like undo and redo.
 *
 * The hash is empty while there are no unsaved changes, so a saved analysis's
 * link opens what was saved. Once the saved analysis catches up with the hash,
 * as when a save's card comes back, the hash is dropped. Anything that
 * replaces the saved analysis and should drop unsaved changes, like restoring
 * a revision, calls `onDiscardChanges`.
 *
 * A drill isn't an unsaved change, and the hash keeps it while it's set.
 */
export const useStoredAnalysis = ({
  savedAnalysis: savedJsAnalysis,
  metadataProvider,
}: UseStoredAnalysisOptions): UseStoredAnalysisResult => {
  const location = useLocation();
  const navigate = useNavigate();
  const hash = location.hash.replace(/^#/, "");
  const savedAnalysis = useMemo(
    () =>
      savedJsAnalysis !== undefined
        ? withoutDrill(
            LibAnalysis.fromJsAnalysis(metadataProvider, savedJsAnalysis),
          )
        : undefined,
    [savedJsAnalysis, metadataProvider],
  );
  const analysis = useMemo(
    () =>
      savedAnalysis !== undefined && hash !== ""
        ? (readHashAnalysis(hash, metadataProvider) ?? savedAnalysis)
        : savedAnalysis,
    [hash, metadataProvider, savedAnalysis],
  );
  const analysisInfo = useMemo(
    () =>
      analysis !== undefined ? LibAnalysis.displayInfo(analysis) : undefined,
    [analysis],
  );
  const hasUnsavedChanges = useMemo(
    () =>
      analysis !== undefined &&
      savedAnalysis !== undefined &&
      !areAnalysesEqual(withoutDrill(analysis), savedAnalysis),
    [analysis, savedAnalysis],
  );
  const shouldRunSavedQuery = useMemo(
    () =>
      analysis !== undefined && savedAnalysis !== undefined
        ? !hasUnsavedChanges || areQueriesEqual(analysis, savedAnalysis)
        : hash === "",
    [hasUnsavedChanges, analysis, savedAnalysis, hash],
  );
  // Whether the hash can be empty for `newAnalysis`: it's the saved one,
  // without a drill.
  const isSaved = useCallback(
    (newAnalysis: LibAnalysis.Analysis) =>
      savedAnalysis !== undefined &&
      areAnalysesEqual(newAnalysis, savedAnalysis),
    [savedAnalysis],
  );

  const navigateToHash = useCallback(
    (hash: string, { replace }: { replace: boolean }) =>
      navigate(
        { pathname: location.pathname, search: location.search, hash },
        { replace },
      ),
    [location.pathname, location.search, navigate],
  );

  const handleChangeAnalysis = useCallback(
    (changes: LibAnalysis.AnalysisChanges) => {
      if (analysis === undefined) {
        return;
      }
      const newAnalysis = LibAnalysis.updateAnalysis(analysis, changes);
      if (!areAnalysesEqual(newAnalysis, analysis)) {
        const newHash = isSaved(newAnalysis)
          ? ""
          : encodeAnalysis(LibAnalysis.toJsAnalysis(newAnalysis));
        navigateToHash(newHash, { replace: false });
      }
    },
    [analysis, isSaved, navigateToHash],
  );

  const handleDiscardChanges = useCallback(() => {
    if (hash !== "") {
      navigateToHash("", { replace: false });
    }
  }, [hash, navigateToHash]);

  const isHashSaved =
    hash !== "" && analysis !== undefined && isSaved(analysis);
  useEffect(() => {
    if (isHashSaved) {
      navigateToHash("", { replace: true });
    }
  }, [isHashSaved, navigateToHash]);

  return {
    analysis,
    analysisInfo,
    hasUnsavedChanges,
    shouldRunSavedQuery,
    onChangeAnalysis: handleChangeAnalysis,
    onDiscardChanges: handleDiscardChanges,
  };
};
