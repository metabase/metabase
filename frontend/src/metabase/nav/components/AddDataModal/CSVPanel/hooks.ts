import { useStorageSetup } from "metabase/common/components/upsells/StoragePurchaseModal";
import { useHasTokenFeature } from "metabase/common/hooks";

import { useAddDataState } from "../hooks";

import { getCsvPanelState } from "./utils";

/**
 * Gathered where the panel is rendered rather than threaded down from the
 * modal, the same way the Sheets panel does it.
 */
export function useCsvPanelState() {
  const {
    areDatabasesLoading,
    areUploadsEnabled,
    canUploadToDatabase,
    canManageUploads,
    hasAttachedDwh,
  } = useAddDataState();
  const {
    isSettingUp,
    hasSetupFailed,
    isLoadingStorageAddOn,
    canPurchaseStorage,
  } = useStorageSetup();
  const hasStorageTokenFeature = useHasTokenFeature("attached_dwh");

  // Listed field by field rather than spread: both hooks carry extra keys, and
  // a spread would let a rename here silently bind to the wrong hook's key.
  return getCsvPanelState({
    areDatabasesLoading,
    areUploadsEnabled,
    canUploadToDatabase,
    canManageUploads,
    hasAttachedDwh,
    hasStorageTokenFeature,
    isSettingUp,
    hasSetupFailed,
    isLoadingStorageAddOn,
    canPurchaseStorage,
  });
}
