import { useEffect, useMemo, useRef } from "react";
import { useAsyncFn } from "react-use";

import { useDataAppDevLog } from "embedding-sdk-package/data-apps/private/hooks/use-data-app-dev-log";
import { useLazySelector } from "embedding-sdk-package/hooks/private/use-lazy-selector";
import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";
import { useSdkLoadingState } from "embedding-sdk-shared/hooks/use-sdk-loading-state";
import {
  type DynamicQueryInput,
  type QueryInput,
  isQuestionDefinition,
} from "embedding-sdk-shared/lib/create-metabase-query/input-guards";
import type { MetabaseQueryObject } from "metabase/embedding-sdk/types/question";

import {
  assertSdkBundleRunsDefinitions,
  getEmbeddingSdkBundle,
  getResolveDatasetQueryFromBundle,
} from "./bundle";
import { stableStringifyQuery } from "./stable-query-key";
import type {
  UseMetabaseQueryObject,
  UseMetabaseQueryObjectResult,
} from "./types";

export type { UseMetabaseQueryObjectResult } from "./types";

type QueryObjectState = {
  query: MetabaseQueryObject;
  queryKey: string;
};

function useMetabaseQueryObjectImpl(
  query: QueryInput,
  dynamicQuery?: DynamicQueryInput,
): UseMetabaseQueryObjectResult {
  const { loadingState } = useSdkLoadingState();

  const loginStatus = useLazySelector(getEmbeddingSdkBundle()?.getLoginStatus);

  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();

  const isEnabled = query.enabled !== false && dynamicQuery?.enabled !== false;

  const queryKey = useMemo(
    () => stableStringifyQuery([query, dynamicQuery]),
    [query, dynamicQuery],
  );
  const queryRef = useRef(query);
  const dynamicQueryRef = useRef(dynamicQuery);
  const pendingQueryKeyRef = useRef<string | null>(null);
  const { logError } = useDataAppDevLog();

  useEffect(() => {
    queryRef.current = query;
    dynamicQueryRef.current = dynamicQuery;
  }, [query, dynamicQuery]);

  const [{ value, error, loading }, resolveQueryObject] =
    useAsyncFn(async (): Promise<QueryObjectState | null> => {
      const resolveDatasetQuery = getResolveDatasetQueryFromBundle();

      if (!reduxStore || !resolveDatasetQuery) {
        return null;
      }

      try {
        if (isQuestionDefinition(queryRef.current)) {
          assertSdkBundleRunsDefinitions();
        }

        const result = await resolveDatasetQuery(reduxStore)(
          queryRef.current,
          dynamicQueryRef.current,
        );

        return {
          // The bundle returns the opaque `DatasetQuery`; the public API publishes
          // the structural `MetabaseQueryObject` instead (see its own docs for why).
          query: result as unknown as MetabaseQueryObject,
          queryKey,
        };
      } catch (error) {
        logError(error);
        throw error;
      }
    }, [logError, queryKey, reduxStore]);

  useEffect(() => {
    if (
      !isEnabled ||
      !reduxStore ||
      !getResolveDatasetQueryFromBundle() ||
      loginStatus?.status !== "success"
    ) {
      return;
    }

    pendingQueryKeyRef.current = queryKey;
    resolveQueryObject();
  }, [
    isEnabled,
    loadingState,
    loginStatus?.status,
    queryKey,
    reduxStore,
    resolveQueryObject,
  ]);

  if (!isEnabled) {
    return { query: null, error: null, isLoading: false };
  }

  if (error && !loading && pendingQueryKeyRef.current === queryKey) {
    return { query: null, error, isLoading: false };
  }

  if (loginStatus?.status !== "success" || value?.queryKey !== queryKey) {
    return { query: null, error: null, isLoading: true };
  }

  return {
    query: value.query,
    error: error ?? null,
    isLoading: loading,
  };
}

/**
 * Resolves a data app query into a query object that can be passed to SDK question components.
 */
export const useMetabaseQueryObject =
  // The implementation takes any query; the public signature checks the dynamic clauses against the query.
  useMetabaseQueryObjectImpl as UseMetabaseQueryObject;
