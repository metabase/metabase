import type { JSX } from "react";
import { t } from "ttag";

import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import {
  getCollection,
  isOfficialCollection,
} from "metabase/common/collections/utils";
import { PLUGIN_OFFICIAL_COLLECTIONS } from "metabase/plugins";
import type { OfficialContentOpts } from "metabase/settings";
import { Box, Icon } from "metabase/ui";
import {
  collection as collectionUrl,
  dashboard as dashboardUrl,
  dataStudioActions,
} from "metabase/urls";
import type { SearchResult } from "metabase-types/api";

export type InfoTextData = {
  link?: string | null;
  icon?: JSX.Element | null;
  label?: string | null;
};

export const getInfoText = (
  result: SearchResult,
  opts: OfficialContentOpts,
): InfoTextData => {
  switch (result.model) {
    case "collection":
      return getCollectionInfoText(result, opts);
    case "database":
      return getDatabaseInfoText();
    case "data-app":
      return { label: t`Data app` };
    case "action":
    case "indexed-entity":
      return getActionInfoText(result);
    case "card":
      return getCardInfoText(result);
    case "dataset":
    default:
      return getCollectionResult(result);
  }
};

const getCardInfoText = (result: SearchResult): InfoTextData => {
  if (result.dashboard) {
    return {
      label: result.dashboard.name,
      icon: (
        <Box ml="-1.5px" display="inherit" pos="relative" top="-0.5px">
          <Icon name="dashboard" size={12} />
        </Box>
      ),
      link: dashboardUrl(result.dashboard),
    };
  }

  return getCollectionResult(result);
};

const getActionInfoText = (result: SearchResult): InfoTextData => {
  if (result.model_id != null) {
    return { label: result.model_name };
  }
  const collectionId = result.collection.id;
  return typeof collectionId === "number"
    ? {
        label: result.collection.name,
        link: dataStudioActions({ expandedIds: [collectionId] }),
      }
    : { label: t`Data actions`, link: dataStudioActions() };
};
const getDatabaseInfoText = (): InfoTextData => {
  return {
    label: t`Database`,
  };
};
const getCollectionInfoText = (
  result: SearchResult,
  opts: OfficialContentOpts,
): InfoTextData => {
  const collection = getCollection(result);
  const authority_level =
    "authority_level" in collection ? collection.authority_level : null;

  if (!isOfficialCollection({ authority_level }, opts)) {
    return {
      label: t`Collection`,
    };
  }
  return {
    label: `${OFFICIAL_COLLECTION.name} ${t`Collection`}`,
  };
};

const getCollectionResult = (result: SearchResult): InfoTextData => {
  const collection = getCollection(result);
  const colUrl = collectionUrl(collection);
  const collectionName = collection.name;
  return collectionName
    ? {
        icon:
          "authority_level" in collection && collection.authority_level ? (
            <Box ml="-1.5px" display="inherit" pos="relative" top="-0.5px">
              <PLUGIN_OFFICIAL_COLLECTIONS.CollectionAuthorityLevelIcon
                size={12}
                collection={collection}
              />
            </Box>
          ) : null,
        link: colUrl,
        label: collectionName,
      }
    : {};
};
