import { getIsSyncUiVisible } from "metabase/common/remote-sync/selectors";

// the page is for admins of an instance where remote sync is set up
export const canAccessTableRemappings = getIsSyncUiVisible;
