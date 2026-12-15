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

const StatsContext = createContext<(query: JsonQuery) => void>(() => {});

export const useRetainStats = () => useContext(StatsContext);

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
