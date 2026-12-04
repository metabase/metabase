import { useCallback } from "react";

import type { UpsellAction } from "metabase/common/components/upsells/components/UpsellCta";
import { useDispatch, useSelector } from "metabase/redux";
import { setOpenModal } from "metabase/redux/ui";
import {
  type UpgradeUrlOpts,
  getUpgradeUrl,
} from "metabase/selectors/settings";
import { useSetting } from "metabase/settings";

export function useUpgradeUrl(opts?: Partial<UpgradeUrlOpts>) {
  return useSelector((state) => getUpgradeUrl(state, opts));
}

/** OSS default of `PLUGIN_ADMIN_SETTINGS.useUpsellFlow`: the upgrade modal on hosted instances, the store's upgrade link otherwise. */
export function useDefaultUpsellFlow(opts: UpgradeUrlOpts): UpsellAction {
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

function useLinkUpsellFlow(opts: UpgradeUrlOpts): UpsellAction {
  return { kind: "externalLink", url: useUpgradeUrl(opts) };
}
