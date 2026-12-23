import { createContext, useContext, useEffect, useState } from "react";
import { useLatest } from "react-use";
import _ from "underscore";

import type { DatasetQuery } from "metabase-types/api";

export type RunQueryTransform = (query: DatasetQuery) => Promise<DatasetQuery>;

/**
 * The transform of a host that shows one query and runs another. Every part of the editor that sends the shown query
 * to the server, such as a step preview or the generated SQL, applies it first.
 */
export const RunQueryTransformContext = createContext<
  RunQueryTransform | undefined
>(undefined);

type TransformedQuery = {
  /** The query to send, or `undefined` while the transform runs and after it failed. */
  query: DatasetQuery | undefined;
  error: unknown;
};

type TransformResult = TransformedQuery & { source: DatasetQuery };

/** `query` as the transform of the host, if any, returns it. */
export function useTransformedRunQuery(query: DatasetQuery): TransformedQuery {
  const transform = useContext(RunQueryTransformContext);
  const transformRef = useLatest(transform);
  const hasTransform = transform != null;
  const [source, setSource] = useState(query);
  const [result, setResult] = useState<TransformResult | null>(null);

  // Hosts build an equal query again on each render, and that must not run the transform again.
  if (source !== query && !_.isEqual(source, query)) {
    setSource(query);
  }

  useEffect(() => {
    if (!hasTransform) {
      return;
    }
    let isCurrent = true;
    transformRef.current?.(source).then(
      (transformed) => {
        if (isCurrent) {
          setResult({ source, query: transformed, error: undefined });
        }
      },
      (error: unknown) => {
        if (isCurrent) {
          setResult({ source, query: undefined, error });
        }
      },
    );
    return () => {
      isCurrent = false;
    };
  }, [source, hasTransform, transformRef]);

  if (!hasTransform) {
    return { query, error: undefined };
  }
  return result?.source === source
    ? { query: result.query, error: result.error }
    : { query: undefined, error: undefined };
}
