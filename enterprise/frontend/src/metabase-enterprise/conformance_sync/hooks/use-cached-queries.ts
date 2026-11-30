import type { AnyAction, ThunkAction } from "@reduxjs/toolkit";
import { useEffect, useMemo } from "react";
import { shallowEqual } from "react-redux";

import { useDispatch, useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";

type Subscription = { unsubscribe: () => void };

/**
 * Keeps one API request per id cached while mounted, and returns the ids with the data of each (`undefined` until it
 * has loaded, and when it fails). Equal ids do not load again. `initiate` and `makeSelector` must be stable.
 */
export function useCachedQueries<Data>(
  ids: readonly number[],
  initiate: (id: number) => ThunkAction<Subscription, State, void, AnyAction>,
  makeSelector: (id: number) => (state: State) => Data | undefined,
): { ids: number[]; data: (Data | undefined)[] } {
  const dispatch = useDispatch();

  const idsKey = ids.join(",");
  const stableIds = useMemo(
    () => (idsKey === "" ? [] : idsKey.split(",").map(Number)),
    [idsKey],
  );

  // the trees and the selection hold any number of ids, so one query hook per id is not possible
  useEffect(() => {
    const subscriptions = stableIds.map((id) => dispatch(initiate(id)));
    return () => {
      subscriptions.forEach((subscription) => subscription.unsubscribe());
    };
  }, [dispatch, initiate, stableIds]);

  const selectors = useMemo(
    () => stableIds.map(makeSelector),
    [makeSelector, stableIds],
  );

  const data = useSelector(
    (state) => selectors.map((select) => select(state)),
    shallowEqual,
  );

  return { ids: stableIds, data };
}
