import { useCallback, useMemo } from "react";

import { getDashboardComplete } from "metabase/dashboard/selectors";
import {
  PROTOTYPE_VERSION,
  type PrototypeIconName,
  usePrototypeSetting,
} from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import { openUrl } from "metabase/redux/app";
import { NAVIGATE_TO_NEW_CARD } from "metabase/redux/dashboard";
import * as Urls from "metabase/urls";
import type { Card, DashboardCard } from "metabase-types/api";

import { type CardAsset, getCardAssets } from "../CardQuerySidebar";

type SavedAsset = Exclude<CardAsset, { kind: "own-question" }>;

export type CardAssetLink = {
  key: string;
  name: string;
  icon: PrototypeIconName;
} & (
  | { kind: "own-question"; card: Card }
  | { kind: "saved"; href: string; onOpen: () => void }
);

const ASSET_ICONS: Record<CardAsset["kind"], PrototypeIconName> = {
  "own-question": "table",
  question: "table",
  metric: "metric",
  measure: "measure",
};

function getAssetUrl(asset: SavedAsset) {
  switch (asset.kind) {
    case "question":
      return Urls.card({ id: asset.id, name: asset.name, type: "question" });
    case "metric":
      return Urls.metricAbout(asset.id);
    case "measure":
      return Urls.table({ id: asset.tableId });
  }
}

/**
 * PROTOTYPE (Version D): where the title of a dashboard card leads: to each saved question,
 * metric or measure on it. A measure has no page of its own, so it leads to its table. Empty in
 * the other versions and where the dashboard doesn't let people open its questions.
 */
export function useCardAssetLinks(
  dashcard: DashboardCard,
  isEnabled: boolean,
): CardAssetLink[] {
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const dispatch = useDispatch();
  const dashboard = useSelector(getDashboardComplete);
  const dashboardId = dashboard?.id;
  const dashboardName = dashboard?.name;

  const openAsset = useCallback(
    (asset: SavedAsset) => {
      if (asset.kind !== "metric") {
        // the page it opens gets the "back to dashboard" button
        dispatch({
          type: NAVIGATE_TO_NEW_CARD,
          payload: { model: "dashboard", id: dashboardId, name: dashboardName },
        });
      }
      dispatch(openUrl(getAssetUrl(asset)));
    },
    [dispatch, dashboardId, dashboardName],
  );

  return useMemo(() => {
    if (!isEnabled || version !== "vd") {
      return [];
    }
    return getCardAssets(dashcard).map((asset, index): CardAssetLink => {
      const shared = {
        key: String(index),
        name: asset.name,
        icon: ASSET_ICONS[asset.kind],
      };
      return asset.kind === "own-question"
        ? { ...shared, kind: "own-question", card: asset.card }
        : {
            ...shared,
            kind: "saved",
            href: getAssetUrl(asset),
            onOpen: () => openAsset(asset),
          };
    });
  }, [dashcard, isEnabled, openAsset, version]);
}
