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

type Subscription = { unsubscribe: () => void };

type StatsQueryRequest = Parameters<
  typeof datasetApi.endpoints.getAdhocStatsQuery.initiate
>[0];

const StatsContext = createContext<((query: StatsQueryRequest) => void) | null>(
  null,
);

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
    (query: StatsQueryRequest) => {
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
