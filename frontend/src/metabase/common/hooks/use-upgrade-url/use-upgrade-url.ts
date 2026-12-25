import { useSelector } from "metabase/redux";
import {
  type UpgradeUrlOpts,
  getUpgradeUrl,
} from "metabase/selectors/settings";

export function useUpgradeUrl(opts?: Partial<UpgradeUrlOpts>) {
  return useSelector((state) => getUpgradeUrl(state, opts));
}
