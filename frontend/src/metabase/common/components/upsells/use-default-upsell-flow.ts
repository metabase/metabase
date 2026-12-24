import { useCallback } from "react";

import { useUpgradeUrl } from "metabase/common/hooks";
import { useDispatch } from "metabase/redux";
import { setOpenModal } from "metabase/redux/ui";
import type { UpgradeUrlOpts } from "metabase/selectors/settings";
import { useSetting } from "metabase/settings";

import type { UpsellAction } from "./components/UpsellCta";

/** OSS default of `PLUGIN_UPSELLS.useUpsellFlow`: the upgrade modal on hosted instances, the store's upgrade link otherwise. */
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
