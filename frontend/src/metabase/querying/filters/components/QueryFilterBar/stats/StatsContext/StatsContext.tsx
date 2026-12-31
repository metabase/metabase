import {
  type PropsWithChildren,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
} from "react";

import { datasetApi } from "metabase/api";
import { useDispatch } from "metabase/redux";
import type { JsonQuery } from "metabase-types/api";

type Subscription = { unsubscribe: () => void };

/** The query's run is slow (the last one, or the one in progress): stats wouldn't make it in time either */
export const SlowRunContext = createContext(false);

export const useIsSlowRun = () => useContext(SlowRunContext);

const StatsContext = createContext<((query: JsonQuery) => void) | null>(null);

export const useRetainStats = () => {
  const retainStats = useContext(StatsContext);
  if (!retainStats) {
    throw new Error("useRetainStats must be used within StatsContextProvider");
  }
  return retainStats;
};

export const StatsContextProvider = ({ children }: PropsWithChildren) => {
  const dispatch = useDispatch();
  const subscriptionsRef = useRef<Subscription[]>([]);

  const retainStats = useCallback(
    (query: JsonQuery) => {
      subscriptionsRef.current.push(
        dispatch(datasetApi.endpoints.getAdhocStatsQuery.initiate(query)),
      );
    },
    [dispatch],
  );

  useEffect(() => {
    const subscriptions = subscriptionsRef.current;
    return () => subscriptions.forEach(({ unsubscribe }) => unsubscribe());
  }, []);

  return <StatsContext value={retainStats}>{children}</StatsContext>;
};
