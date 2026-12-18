import { getCurrentMetabaseInstanceUrl } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";
import { useSetting } from "metabase/settings";
import { isEmpty } from "metabase/utils/validate";

/**
 * The address of this instance with its subpath: the site URL, or the
 * address in the browser when the site URL isn't set.
 */
export function useInstanceUrl() {
  const siteUrl = useSetting("site-url");

  return isEmpty(siteUrl) ? getCurrentMetabaseInstanceUrl() : siteUrl;
}
