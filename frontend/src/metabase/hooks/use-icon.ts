import { useCallback } from "react";

import { INSTANCE_ANALYTICS_COLLECTION } from "metabase/common/collections/constants";
import {
  getCollectionIcon,
  isInstanceAnalyticsCollection,
} from "metabase/common/collections/utils";
import { isContentVerificationEnabled } from "metabase/common/moderation/utils";
import type { IconData, ObjectWithModel } from "metabase/common/utils/icon";
import { modelIconMap } from "metabase/common/utils/icon";
import { PLUGIN_CUSTOM_VIZ } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
  getIsSyncedContentOfficial,
} from "metabase/settings";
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

export const useGetIcon = () => {
  const getIconForVizType = useGetIconForVisualizationType();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isRemoteSyncMarkOfficial = useSelector(getIsRemoteSyncMarkOfficial);
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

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
        return getCollectionIcon(
          {
            id: item.id,
            type: item.type,
            authority_level:
              item.authority_level ?? item.collection_authority_level,
            is_personal: item.is_personal,
            location: item.location,
            is_remote_synced: item.is_remote_synced,
            is_library_root: item.is_library_root,
          },
          { isTenantUser, isRemoteSyncEnabled, isRemoteSyncMarkOfficial },
        );
      }

      if (item.model === "card" && item.display) {
        return getIconForVizType(item.display);
      }

      if (
        isContentVerificationEnabled({ isSyncedContentOfficial }) &&
        item.model === "dataset" &&
        item.moderated_status === "verified"
      ) {
        return { name: "model_with_badge" };
      }

      return { name: modelIconMap?.[item.model] ?? "unknown" };
    },
    [
      getIconForVizType,
      isRemoteSyncEnabled,
      isRemoteSyncMarkOfficial,
      isSyncedContentOfficial,
    ],
  );
};
