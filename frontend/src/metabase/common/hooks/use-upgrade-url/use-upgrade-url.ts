import { useCallback } from "react";

import { useDispatch, useSelector } from "metabase/redux";
import { setOpenModal } from "metabase/redux/ui";
import {
  type UpgradeUrlOpts,
  getUpgradeUrl,
} from "metabase/selectors/settings";
import { useSetting } from "metabase/settings";
import type { TokenFeature } from "metabase-types/api";

export function useUpgradeUrl(opts?: UpgradeUrlOpts) {
  return useSelector((state) => getUpgradeUrl(state, opts));
}

export interface UpsellFlowOpts {
  campaign: string;
  location: string;
  feature?: TokenFeature;
}

export interface UpsellFlow {
  url: string | undefined;
  onClick: (() => void) | undefined;
  campaign: string;
  location: string;
}

/**
 * OSS default of `PLUGIN_ADMIN_SETTINGS.useUpsellFlow`: hosted instances open
 * the upgrade modal, self-hosted ones link to the upgrade page.
 */
export function useDefaultUpsellFlow({
  campaign,
  location,
  feature,
}: UpsellFlowOpts): UpsellFlow {
  const dispatch = useDispatch();
  const isHosted = useSetting("is-hosted?");
  const url = useUpgradeUrl({ campaign, location, feature });
  const openModal = useCallback(() => {
    dispatch(setOpenModal("upgrade"));
  }, [dispatch]);

  return isHosted
    ? { url: undefined, onClick: openModal, campaign, location }
    : { url, onClick: undefined, campaign, location };
}
