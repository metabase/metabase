import { getUserIsAdmin } from "metabase/current-user";
import { PLUGIN_OFFICIAL_COLLECTIONS } from "metabase/plugins";
import { useSelector } from "metabase/redux";

export function FormAuthorityLevelField() {
  const isAdmin = useSelector(getUserIsAdmin);
  if (!isAdmin) {
    return null;
  }

  return (
    <PLUGIN_OFFICIAL_COLLECTIONS.FormCollectionAuthorityLevelPicker name="authority_level" />
  );
}
