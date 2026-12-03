import { useCallback } from "react";

import type { UpsellAction } from "metabase/common/components/upsells/components/UpsellCta";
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

/**
 * OSS default of `PLUGIN_ADMIN_SETTINGS.useUpsellFlow`: hosted instances open
 * the upgrade modal, self-hosted ones link to the upgrade page.
 */
export function useDefaultUpsellFlow(opts: UpsellFlowOpts): UpsellAction {
  const modalFlow = useModalUpsellFlow();
  const linkFlow = useLinkUpsellFlow(opts);
  return useSetting("is-hosted?") ? modalFlow : linkFlow;
}

function useModalUpsellFlow(): UpsellAction {
  const dispatch = useDispatch();
  const onClick = useCallback(() => {
    dispatch(setOpenModal("upgrade"));
  }, [dispatch]);
  return { kind: "callback", onClick };
}

function useLinkUpsellFlow(opts: UpsellFlowOpts): UpsellAction {
  return { kind: "externalLink", url: useUpgradeUrl(opts) };
}
