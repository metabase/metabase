import { useEffect, useState } from "react";

import type { Dispatch } from "metabase/redux/store";

type ReferenceFetchState = {
  loading: boolean;
  loadingError: unknown;
};

const INITIAL: ReferenceFetchState = { loading: true, loadingError: null };

export function useReferenceFetch<Id extends number>(
  fetchData: (dispatch: Dispatch, id: Id) => unknown,
  dispatch: Dispatch,
  id: Id,
): ReferenceFetchState {
  const [result, setResult] = useState<{
    id: Id;
    state: ReferenceFetchState;
  }>();

  useEffect(() => {
    let isCancelled = false;
    setResult(undefined);

    async function load() {
      try {
        await fetchData(dispatch, id);
        if (!isCancelled) {
          setResult({ id, state: { loading: false, loadingError: null } });
        }
      } catch (error) {
        if (!isCancelled) {
          console.error(error);
          setResult({ id, state: { loading: false, loadingError: error } });
        }
      }
    }

    void load();
    return () => {
      isCancelled = true;
    };
  }, [dispatch, fetchData, id]);

  return result?.id === id ? result.state : INITIAL;
}
