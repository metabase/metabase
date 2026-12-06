import { useCallback } from "react";

import {
  INSTANCE_ANALYTICS_COLLECTION,
  OFFICIAL_COLLECTION,
  PERSONAL_COLLECTIONS,
} from "metabase/common/collections/constants";
import {
  isInstanceAnalyticsCollection,
  isOfficialCollection,
  isSyncedCollection,
} from "metabase/common/collections/utils";
import { isContentVerificationEnabled } from "metabase/common/moderation/utils";
import type { IconData, ObjectWithModel } from "metabase/common/utils/icon";
import { modelIconMap } from "metabase/common/utils/icon";
import { PLUGIN_CUSTOM_VIZ, PLUGIN_LIBRARY } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import { getIconForVisualizationType } from "metabase/viz-core";
import type { VisualizationDisplay } from "metabase-types/api";

export const useGetIconForVisualizationType = () => {
  const getCustomVizIcon = PLUGIN_CUSTOM_VIZ.useCustomVizPluginsIcon();

  return useCallback(
    (display: VisualizationDisplay): IconData => {
      if (PLUGIN_CUSTOM_VIZ.isCustomVizDisplay(display)) {
        const { icon, isLoading } = getCustomVizIcon(display);
        if (isLoading || !icon) {
          return { name: "unknown" };
        }
        return icon;
      }
      return getIconForVisualizationType(display);
    },
    [getCustomVizIcon],
  );
};

export const useGetIconBase = () => {
  const getIconForVizType = useGetIconForVisualizationType();

  return useCallback(
    /** get an Icon for any entity object, doesn't depend on the entity system */
    (item: ObjectWithModel): IconData => {
      if (item.model === "card" && item.display) {
        return getIconForVizType(item.display);
      }

      if (item.model === "collection" && item.id === PERSONAL_COLLECTIONS.id) {
        return { name: "group" };
      }

      if (
        item.model === "collection" &&
        item.is_personal &&
        item.location === "/"
      ) {
        return { name: "person" };
      }

      if (item.model === "collection" && item.id === "databases") {
        return { name: "database" };
      }

      if (item.model === "collection" && item.is_library_root === true) {
        switch (item.type) {
          case "library":
            return { name: "repository" };
          case "library-data":
            return { name: "table" };
          case "library-metrics":
            return { name: "metric" };
          case "library-dashboards":
            return { name: "dashboard" };
        }
      }

      return { name: modelIconMap?.[item.model] ?? "unknown" };
    },
    [getIconForVizType],
  );
};

export const useGetIcon = () => {
  const getIconBase = useGetIconBase();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);

  return useCallback(
    (
      item: ObjectWithModel,
      { isTenantUser = false }: { isTenantUser?: boolean } = {},
    ): IconData => {
      if (
        isInstanceAnalyticsCollection({
          type: item.type || item.collection_type,
        })
      ) {
        return { name: INSTANCE_ANALYTICS_COLLECTION.icon };
      }

      if (item.model === "collection") {
        if (PLUGIN_LIBRARY.isLibraryCollectionType(item.type)) {
          return getIconBase(item);
        }

        if (!isTenantUser && isSyncedCollection(item)) {
          return { name: "synced_collection" };
        }

        if (
          isOfficialCollection(
            {
              authority_level:
                item.authority_level ?? item.collection_authority_level,
            },
            { isRemoteSyncEnabled },
          )
        ) {
          return {
            name: OFFICIAL_COLLECTION.icon,
            color: OFFICIAL_COLLECTION.color,
            tooltip: OFFICIAL_COLLECTION.tooltips?.default,
          };
        }
      }

      if (
        isContentVerificationEnabled({ isRemoteSyncEnabled }) &&
        item.model === "dataset" &&
        item.moderated_status === "verified"
      ) {
        return { name: "model_with_badge" };
      }

      return getIconBase(item);
    },
    [getIconBase, isRemoteSyncEnabled],
  );
};
